package pl.magazyn.skaner

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.atomic.AtomicInteger
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Odczyt napisów z klatek aparatu (ML Kit, model wbudowany - działa bez internetu).
 * Co [minIntervalMs] bierze jedną klatkę i oddaje [onFrame] odczytane linie z wysokością znaków; pozostałe klatki pomija.
 * [onFrame] wołane jest na wątku głównym.
 *
 * Poprawa obrazu ([enhance]): kolorowe i stylizowane napisy często giną w zwykłym obrazie, więc oprócz oryginału czytamy jeszcze
 * dwa warianty widocznego okna: skalę szarości z rozciągniętym kontrastem i kanał koloru o największym kontraście
 * (litera i tło o podobnej jasności, ale innym kolorze). Linie ze wszystkich wariantów są łączone. Jeśli taki odczyt trwa
 * zbyt długo (wolny telefon), analizator sam wraca do samego oryginału.
 */
class OcrAnalyzer(
    private val onFrame: (List<OcrLine>) -> Unit,
    private val minIntervalMs: Long = 400L,
    /** Czytnik kodów kreskowych (opcjonalnie): w trybie Foto kod widoczny w oknie jest czytany razem z napisami. */
    private val codeScanner: BarcodeScanner? = null,
    private val onCodes: (List<String>) -> Unit = {}
) : ImageAnalysis.Analyzer {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val main = Handler(Looper.getMainLooper())
    private var lastAt = 0L

    @Volatile
    private var variantsTooSlow = false

    @Volatile
    private var variantCycleMs = 0L

    /** Zwraca fragment obrazu (w pikselach obrazu po obrocie), z którego czytamy napisy, albo null = cały obraz. Wołane z wątku analizy. */
    @Volatile
    var region: ((Int, Int) -> PhotoRegion.Rect?)? = null

    /** Gdy false, klatki są tylko zwalniane (np. gdy otwarta jest karta produktu albo podgląd jest zatrzymany). */
    @Volatile
    var enabled: Boolean = true

    /** Poprawa obrazu (dodatkowe warianty obrazu do odczytu). */
    @Volatile
    var enhance: Boolean = true

    /** Zbiera linie z kilku odczytów tej samej klatki; gdy ostatni się skończy, oddaje połączony wynik i zwalnia klatkę. */
    private inner class Pass(private var pending: Int, private val startedAt: Long, private val variants: Boolean) {
        private val all = ArrayList<OcrLine>()
        private var okCount = 0

        @Synchronized
        fun add(lines: List<OcrLine>) {
            all.addAll(lines)
            okCount++
        }

        fun finishOne() {
            var result: List<OcrLine>? = null
            var ok = false
            synchronized(this) {
                pending--
                if (pending == 0) {
                    result = OcrMerge.merge(all)
                    ok = okCount > 0
                }
            }
            val merged = result ?: return
            if (variants) {
                val took = SystemClock.elapsedRealtime() - startedAt
                variantCycleMs = if (variantCycleMs == 0L) took else (variantCycleMs * 3 + took) / 4
                if (variantCycleMs > SLOW_MS) variantsTooSlow = true
            }
            if (ok) main.post { onFrame(merged) }
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    override fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (!enabled || media == null) {
            proxy.close()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val ocr = now - lastAt >= minIntervalMs
        val codes = codeScanner != null
        if (!ocr && !codes) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val upright = rotation == 90 || rotation == 270
        val area = region?.invoke(if (upright) proxy.height else proxy.width, if (upright) proxy.width else proxy.height)
        // klatka jest zwalniana, gdy skończą z niej korzystać wszyscy: czytnik kodów, odczyt oryginału i przygotowanie wariantów
        val holders = AtomicInteger((if (codes) 1 else 0) + (if (ocr) 2 else 0))
        val release = {
            if (holders.decrementAndGet() == 0) proxy.close()
        }
        if (codes) {
            codeScanner!!.process(InputImage.fromMediaImage(media, rotation))
                .addOnSuccessListener { list ->
                    val found = codesOf(list, area)
                    if (found.isNotEmpty()) onCodes(found)
                }
                .addOnCompleteListener { release() }
        }
        if (!ocr) return
        lastAt = now
        val variants = enhance && !variantsTooSlow
        val pass = Pass(if (variants) 1 + VARIANTS else 1, now, variants)
        recognizer.process(InputImage.fromMediaImage(media, rotation))
            .addOnSuccessListener { text -> pass.add(lines(text, area)) }
            .addOnCompleteListener {
                pass.finishOne()
                release()
            }
        if (variants) {
            val bitmaps = try {
                enhancedVariants(proxy, rotation)
            } catch (t: Throwable) {
                null
            }
            release()
            if (bitmaps == null) {
                variantsTooSlow = true
                repeat(VARIANTS) { pass.finishOne() }
            } else {
                for ((_, bmp) in bitmaps) {
                    recognizer.process(InputImage.fromBitmap(bmp, 0))
                        .addOnSuccessListener { text -> pass.add(lines(text, null)) }
                        .addOnCompleteListener { pass.finishOne() }
                }
            }
        } else {
            release()
        }
    }

    /** Warianty obrazu z widocznego okna: klatkę obracamy tak jak widzi ją człowiek, wycinamy okno i poprawiamy. */
    private fun enhancedVariants(proxy: ImageProxy, rotation: Int): List<Pair<String, Bitmap>> {
        val src = proxy.toBitmap()
        val upright = if (rotation == 0) {
            src
        } else {
            val m = Matrix()
            m.postRotate(rotation.toFloat())
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        }
        val area = region?.invoke(upright.width, upright.height)
        return enhancedFrom(crop(upright, area))
    }

    fun close() {
        recognizer.close()
    }

    companion object {
        private const val VARIANTS = 2
        private const val SLOW_MS = 1600L

        /** Różne kody kreskowe ([Barcode.rawValue]) ze środkiem w oknie [area] (null = cały obraz). */
        fun codesOf(list: List<Barcode>, area: PhotoRegion.Rect? = null): List<String> {
            val out = ArrayList<String>()
            for (b in list) {
                val raw = b.rawValue?.trim()
                if (raw.isNullOrEmpty()) continue
                val r = b.boundingBox
                if (area != null && r != null && !area.contains(r.exactCenterX(), r.exactCenterY())) continue
                if (raw !in out) out.add(raw)
            }
            return out
        }

        /** Wycina [area] (w pikselach obrazu) albo zwraca cały obraz, gdy okna nie znamy. */
        internal fun crop(bmp: Bitmap, area: PhotoRegion.Rect?): Bitmap {
            if (area == null) return bmp
            val x = area.left.toInt().coerceIn(0, bmp.width - 1)
            val y = area.top.toInt().coerceIn(0, bmp.height - 1)
            val w = (area.right.toInt() - x).coerceIn(1, bmp.width - x)
            val h = (area.bottom.toInt() - y).coerceIn(1, bmp.height - y)
            return if (x == 0 && y == 0 && w == bmp.width && h == bmp.height) bmp else Bitmap.createBitmap(bmp, x, y, w, h)
        }

        /** Dwa warianty obrazu do odczytu: "kontrast" (szarość z rozciągniętym kontrastem) i "kanal" (kanał koloru o największym kontraście). */
        internal fun enhancedFrom(bmp: Bitmap): List<Pair<String, Bitmap>> {
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            return listOf(
                "kontrast" to Bitmap.createBitmap(ImageEnhance.stretchedGray(px), w, h, Bitmap.Config.ARGB_8888),
                "kanal" to Bitmap.createBitmap(ImageEnhance.bestChannel(px), w, h, Bitmap.Config.ARGB_8888)
            )
        }

        /** Linie tekstu z wysokością znaków (krótszy bok ramki linii: dla poziomego tekstu to wysokość). */
        fun lines(text: Text, area: PhotoRegion.Rect? = null): List<OcrLine> {
            val out = ArrayList<OcrLine>()
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    val r = line.boundingBox
                    if (area != null && r != null && !area.contains(r.exactCenterX(), r.exactCenterY())) continue
                    val h = if (r == null) 0f else minOf(r.width(), r.height()).toFloat()
                    out.add(OcrLine(line.text, h))
                }
            }
            return out
        }

        /** Odczyt z gotowego obrazu (testy na emulatorze). [done] dostaje linie albo null przy błędzie. */
        fun recognize(bitmap: Bitmap, done: (List<OcrLine>?) -> Unit) {
            val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            rec.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { done(lines(it)) }
                .addOnFailureListener { done(null) }
                .addOnCompleteListener { rec.close() }
        }

        /**
         * Odczyt z gotowego obrazu we wszystkich wariantach (testy na emulatorze): "oryginal", "kontrast", "kanal".
         * [done] dostaje linie każdego wariantu (pusta lista przy błędzie odczytu tego wariantu).
         */
        fun recognizeVariants(bitmap: Bitmap, done: (Map<String, List<OcrLine>>) -> Unit) {
            val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val all = listOf("oryginal" to bitmap) + enhancedFrom(bitmap)
            val out = LinkedHashMap<String, List<OcrLine>>()
            for ((name, _) in all) out[name] = emptyList()
            var left = all.size
            for ((name, bmp) in all) {
                rec.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { out[name] = lines(it) }
                    .addOnCompleteListener {
                        left--
                        if (left == 0) {
                            rec.close()
                            done(out)
                        }
                    }
            }
        }
    }
}
