package pl.magazyn.foto

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Odczyt napisów z klatek aparatu (ML Kit, model wbudowany - działa bez internetu).
 * Co [minIntervalMs] bierze jedną klatkę i oddaje [onFrame] odczytane linie z wysokością znaków; pozostałe klatki pomija.
 * [onFrame] wołane jest na wątku głównym.
 */
class OcrAnalyzer(
    private val onFrame: (List<OcrLine>) -> Unit,
    private val minIntervalMs: Long = 400L
) : ImageAnalysis.Analyzer {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var lastAt = 0L

    /** Gdy false, klatki są tylko zwalniane (np. gdy otwarta jest karta produktu albo podgląd jest zatrzymany). */
    @Volatile
    var enabled: Boolean = true

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    override fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        val now = SystemClock.elapsedRealtime()
        if (!enabled || media == null || now - lastAt < minIntervalMs) {
            proxy.close()
            return
        }
        lastAt = now
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        recognizer.process(image)
            .addOnSuccessListener { text -> onFrame(lines(text)) }
            .addOnCompleteListener { proxy.close() }
    }

    fun close() {
        recognizer.close()
    }

    companion object {
        /** Linie tekstu z wysokością znaków (krótszy bok ramki linii: dla poziomego tekstu to wysokość). */
        fun lines(text: Text): List<OcrLine> {
            val out = ArrayList<OcrLine>()
            for (block in text.textBlocks) {
                for (line in block.lines) {
                    val r = line.boundingBox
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
    }
}
