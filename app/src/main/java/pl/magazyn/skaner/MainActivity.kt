package pl.magazyn.skaner

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import pl.magazyn.skaner.databinding.ActivityMainBinding
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Skaner kodów kreskowych -> komputer (Wi-Fi), wersja 2.
 *
 * Aplikacja skanuje kod aparatem i wysyła go do programu "odbiornik" na komputerze, który:
 *  - wpisuje kod (z Enterem) w aktywną komórkę Excela,
 *  - odsyła nazwę i stan produktu (karta na ekranie telefonu),
 *  - na życzenie przyjmuje ilość wpisaną na telefonie i wstawia ją w pole Ilość w Excelu.
 *
 * Protokół (jedna linia na żądanie, pola oddzielone tabulatorem w odpowiedzi):
 *   żądanie:  PIN|POLECENIE|treść          (POLECENIE = PING, SCAN, QTY, CANCEL)
 *   odpowiedź: OK<TAB>FOUND<TAB>tryb<TAB>nazwa<TAB>stan<TAB>j.m<TAB>cena<TAB>vat
 *              OK<TAB>NOTFOUND<TAB>tryb | OK<TAB>TYPED | OK<TAB>DONE<TAB>tekst | OK<TAB>PING<TAB>COM/NOCOM
 *              BUSY<TAB>WAITING|EXCEL|FOCUS | ERR<TAB>komunikat
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private enum class Phase { SCANNING, BUSY, CARD, SETTINGS }

    private class Reply(val ok: Boolean, val f: List<String>, val error: String)

    private var phase = Phase.SCANNING
    private var camera: Camera? = null
    private var torchOn = false

    private var currentMode = "OTHER"
    private var currentName = ""
    private var currentUnit = ""
    private var qtyCardVisible = false

    private var lastCode = ""
    private var lastSentAt = 0L

    private val recent = ArrayList<String>()
    private val handler = Handler(Looper.getMainLooper())
    private val hideCardRunnable = Runnable { hideCard() }

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val netExecutor = Executors.newSingleThreadExecutor()

    private val tone: ToneGenerator? by lazy {
        runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull()
    }

    private val scanner by lazy {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(
                Barcode.FORMAT_EAN_13,
                Barcode.FORMAT_EAN_8,
                Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E,
                Barcode.FORMAT_CODE_128,
                Barcode.FORMAT_CODE_39
            )
            .build()
        BarcodeScanning.getClient(options)
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                showCard(
                    "BRAK ZGODY", COLOR_RED, "Aparat jest wyłączony",
                    "Włącz uprawnienie do aparatu: Ustawienia telefonu > Aplikacje > Skaner do Excela > Uprawnienia."
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        binding.ipInput.setText(prefs.getString("ip", ""))
        binding.portInput.setText(prefs.getString("port", DEFAULT_PORT.toString()))
        binding.pinInput.setText(prefs.getString("pin", "1234"))
        binding.phoneQtySwitch.isChecked = prefs.getBoolean("phoneQty", true)

        setConnection(if (binding.ipInput.text.isNullOrBlank()) CONN_NONE else CONN_UNKNOWN)

        binding.settingsBtn.setOnClickListener { openSettings() }
        binding.closeBtn.setOnClickListener { closeSettings() }
        binding.saveBtn.setOnClickListener { saveAndTest() }

        binding.torchBtn.setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
            binding.torchBtn.setTextColor(if (torchOn) COLOR_AMBER else COLOR_WHITE)
            binding.torchBtn.text = if (torchOn) "Latarka: wł." else "Latarka"
        }

        binding.minusBtn.setOnClickListener { changeQty(-1.0) }
        binding.plusBtn.setOnClickListener { changeQty(1.0) }
        binding.confirmBtn.setOnClickListener { confirmQty() }
        binding.cancelBtn.setOnClickListener { cancelCard() }

        if (binding.ipInput.text.isNullOrBlank()) {
            openSettings()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ------------------------------------------------------------------ aparat

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(binding.preview.surfaceProvider)

            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(720, 1280))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { proxy -> analyze(proxy) }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                showCard("BŁĄD", COLOR_RED, "Nie udało się uruchomić aparatu", e.message ?: "")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { list ->
                val raw = list.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                if (raw != null) {
                    onCode(raw.trim())
                }
            }
            .addOnCompleteListener { proxy.close() }
    }

    // Wywoływane na wątku głównym (domyślny executor listenerów ML Kit).
    internal fun onCode(code: String) {
        if (phase != Phase.SCANNING) return
        val now = System.currentTimeMillis()
        if (now - lastSentAt < MIN_GAP_MS) return
        if (code == lastCode && now - lastSentAt < SAME_CODE_GAP_MS) return

        phase = Phase.BUSY
        lastCode = code
        lastSentAt = now
        request("SCAN", code, SCAN_TIMEOUT_MS) { reply -> onScanReply(code, reply) }
    }

    // ------------------------------------------------------------------ sieć

    private fun request(cmd: String, payload: String, readTimeoutMs: Int, done: (Reply) -> Unit) {
        val host = binding.ipInput.text.toString().trim()
        val port = binding.portInput.text.toString().trim().toIntOrNull() ?: DEFAULT_PORT
        val pin = binding.pinInput.text.toString().trim()

        if (host.isEmpty()) {
            done(Reply(false, emptyList(), "Wpisz adres komputera w ustawieniach."))
            return
        }

        netExecutor.execute {
            val reply: Reply = try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    socket.soTimeout = readTimeoutMs
                    val out = socket.getOutputStream()
                    out.write("$pin|$cmd|$payload\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    val line = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                    if (line == null) {
                        Reply(false, emptyList(), "Komputer zamknął połączenie bez odpowiedzi.")
                    } else {
                        Reply(true, line.split("\t"), "")
                    }
                }
            } catch (e: SocketTimeoutException) {
                Reply(false, emptyList(), "Komputer nie odpowiedział na czas. Sprawdź ekran Excela, może czeka tam okno dialogowe.")
            } catch (e: Exception) {
                Reply(false, emptyList(), "Brak połączenia z komputerem (${e.message}). Sprawdź IP, Wi-Fi i czy odbiornik działa.")
            }
            runOnUiThread { done(reply) }
        }
    }

    // ------------------------------------------------------------------ odpowiedź na skan

    private fun onScanReply(code: String, r: Reply) {
        lastSentAt = System.currentTimeMillis()

        if (!r.ok) {
            setConnection(CONN_FAIL)
            showCard("BŁĄD", COLOR_RED, "Nie wysłano kodu $code", r.error)
            feedback(false)
            phase = Phase.SCANNING
            hideCardLater(6000)
            return
        }

        setConnection(CONN_OK)
        val f = r.f
        when (f.getOrNull(0)) {
            "OK" -> when (f.getOrNull(1)) {
                "FOUND" -> showFound(f)
                "NOTFOUND" -> {
                    showCard(
                        "NIE MA W BAZIE", COLOR_RED, "Kod: $code",
                        "Na komputerze pojawiło się pytanie o dodanie produktu. Odpowiedz tam (OK = dodaj, Anuluj = rezygnacja)."
                    )
                    feedback(false)
                    addRecent("Nie znaleziono: $code")
                    phase = Phase.SCANNING
                    hideCardLater(6000)
                }
                else -> {
                    showCard(
                        "WPISANO", COLOR_BLUE, "Kod: $code",
                        "Kod wpisany w Excela. Odbiornik nie widzi skoroszytu z bazą, więc nie mogę pokazać nazwy produktu."
                    )
                    feedback(true)
                    phase = Phase.SCANNING
                    hideCardLater(4000)
                }
            }
            "BUSY" -> {
                val text = when (f.getOrNull(1)) {
                    "WAITING" -> "Najpierw wpisz ilość poprzedniego produktu (kursor czeka w polu Ilość na komputerze)."
                    "FOCUS" -> "Na komputerze aktywne jest inne okno niż Excel. Kliknij w Excela i zeskanuj ponownie."
                    else -> "Excel jest zajęty (edycja komórki albo otwarte okno dialogowe). Zamknij je i zeskanuj ponownie."
                }
                showCard("CZEKAJ", COLOR_AMBER, "Kod nie został wpisany", text)
                feedback(false)
                phase = Phase.SCANNING
                hideCardLater(5000)
            }
            else -> {
                showCard("BŁĄD", COLOR_RED, "Komputer odrzucił kod", f.getOrNull(1) ?: "Sprawdź PIN w ustawieniach.")
                feedback(false)
                phase = Phase.SCANNING
                hideCardLater(6000)
            }
        }
    }

    private fun showFound(f: List<String>) {
        val mode = f.getOrNull(2) ?: "OTHER"
        val name = f.getOrNull(3) ?: ""
        val stock = (f.getOrNull(4) ?: "").replace('.', ',')
        val unit = f.getOrNull(5) ?: ""
        val price = (f.getOrNull(6) ?: "").replace('.', ',')
        val vat = f.getOrNull(7) ?: ""

        val info = buildString {
            append("Stan: ").append(if (stock.isEmpty()) "0" else stock).append(' ').append(unit)
            if (price.isNotEmpty()) append("   ·   cena: ").append(price).append(" zł")
            if (vat.isNotEmpty()) append("   ·   VAT ").append(vat)
        }

        currentMode = mode
        currentName = name
        currentUnit = unit
        feedback(true)

        val phoneQty = binding.phoneQtySwitch.isChecked
        if (phoneQty && (mode == "ADD" || mode == "REMOVE")) {
            val remove = mode == "REMOVE"
            showCard(
                if (remove) "USUWANIE" else "DODAWANIE",
                if (remove) COLOR_RED else COLOR_GREEN,
                name, info,
                showQty = true,
                unit = unit,
                confirmLabel = if (remove) "USUŃ" else "DODAJ",
                confirmRed = remove
            )
            binding.qtyInput.setText("1")
            binding.qtyInput.setSelection(binding.qtyInput.text.length)
            phase = Phase.CARD
        } else {
            val chip = when (mode) {
                "ADD" -> "ZNALEZIONO · wpisz ilość na komputerze"
                "REMOVE" -> "ZNALEZIONO · wpisz ilość na komputerze"
                else -> "ZNALEZIONO"
            }
            showCard(chip, COLOR_GREEN, name, info)
            addRecent("Zeskanowano: $name")
            phase = Phase.SCANNING
            hideCardLater(4500)
        }
    }

    // ------------------------------------------------------------------ ilość na telefonie

    private fun changeQty(delta: Double) {
        if (phase != Phase.CARD) return
        val cur = binding.qtyInput.text.toString().trim().replace(',', '.').toDoubleOrNull() ?: 0.0
        var next = cur + delta
        if (next < 1.0) next = 1.0
        val text = if (next == Math.floor(next)) next.toLong().toString() else next.toString()
        binding.qtyInput.setText(text)
        binding.qtyInput.setSelection(binding.qtyInput.text.length)
    }

    private fun confirmQty() {
        if (phase != Phase.CARD) return
        val raw = binding.qtyInput.text.toString().trim().replace(',', '.')
        val q = raw.toDoubleOrNull()
        if (q == null || q <= 0.0) {
            binding.infoView.text = "Wpisz ilość większą od zera."
            binding.infoView.setTextColor(COLOR_AMBER)
            return
        }
        hideKeyboard()
        phase = Phase.BUSY
        setCardButtonsEnabled(false)
        request("QTY", raw, QTY_TIMEOUT_MS) { reply -> onQtyReply(reply) }
    }

    private fun onQtyReply(r: Reply) {
        setCardButtonsEnabled(true)

        if (!r.ok) {
            setConnection(CONN_FAIL)
            phase = Phase.CARD
            binding.infoView.text = r.error
            binding.infoView.setTextColor(COLOR_RED)
            feedback(false)
            return
        }

        setConnection(CONN_OK)
        val f = r.f
        if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "DONE") {
            val text = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Zapisano w Excelu."
            val remove = currentMode == "REMOVE"
            showCard(if (remove) "USUNIĘTO" else "DODANO", if (remove) COLOR_RED else COLOR_GREEN, text, "")
            addRecent(text)
            feedbackDone()
            phase = Phase.SCANNING
            lastSentAt = System.currentTimeMillis()
            hideCardLater(2500)
        } else {
            phase = Phase.CARD
            val msg = when (f.getOrNull(0)) {
                "BUSY" -> "Excel jest zajęty (edycja komórki albo okno dialogowe). Zamknij je i spróbuj ponownie."
                else -> f.getOrNull(1) ?: "Nie udało się zapisać ilości."
            }
            binding.infoView.text = msg
            binding.infoView.setTextColor(COLOR_RED)
            feedback(false)
        }
    }

    private fun cancelCard() {
        if (qtyCardVisible && phase == Phase.CARD) {
            // Wyczyść oczekujący kod w Excelu (nie czekamy na odpowiedź).
            request("CANCEL", "", CANCEL_TIMEOUT_MS) { }
        }
        hideCard()
    }

    private fun setCardButtonsEnabled(enabled: Boolean) {
        binding.confirmBtn.isEnabled = enabled
        binding.cancelBtn.isEnabled = enabled
        binding.minusBtn.isEnabled = enabled
        binding.plusBtn.isEnabled = enabled
        binding.qtyInput.isEnabled = enabled
    }

    // ------------------------------------------------------------------ karta / panel

    private fun showCard(
        chip: String,
        chipColor: Int,
        title: String,
        info: String,
        showQty: Boolean = false,
        unit: String = "",
        confirmLabel: String = "",
        confirmRed: Boolean = false
    ) {
        handler.removeCallbacks(hideCardRunnable)
        qtyCardVisible = showQty
        binding.idleGroup.visibility = View.GONE
        binding.cardGroup.visibility = View.VISIBLE
        binding.modeChip.text = chip
        binding.modeChip.setTextColor(chipColor)
        binding.nameView.text = title
        binding.infoView.text = info
        binding.infoView.setTextColor(COLOR_SECONDARY)
        binding.infoView.visibility = if (info.isEmpty()) View.GONE else View.VISIBLE

        val vis = if (showQty) View.VISIBLE else View.GONE
        binding.qtyRow.visibility = vis
        binding.confirmBtn.visibility = vis
        binding.cancelBtn.visibility = vis
        if (showQty) {
            binding.unitView.text = unit
            binding.confirmBtn.text = confirmLabel
            binding.confirmBtn.setBackgroundResource(if (confirmRed) R.drawable.bg_btn_red else R.drawable.bg_btn_green)
        }
    }

    private fun hideCard() {
        handler.removeCallbacks(hideCardRunnable)
        qtyCardVisible = false
        binding.cardGroup.visibility = View.GONE
        binding.idleGroup.visibility = View.VISIBLE
        hideKeyboard()
        if (phase != Phase.SETTINGS) phase = Phase.SCANNING
    }

    private fun hideCardLater(ms: Long) {
        handler.removeCallbacks(hideCardRunnable)
        handler.postDelayed(hideCardRunnable, ms)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun addRecent(text: String) {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        recent.add(0, "$time  $text")
        while (recent.size > 4) recent.removeAt(recent.size - 1)
        binding.recentView.text = recent.joinToString("\n")
    }

    // ------------------------------------------------------------------ ustawienia

    private fun openSettings() {
        handler.removeCallbacks(hideCardRunnable)
        hideCard()
        phase = Phase.SETTINGS
        binding.settingsOverlay.visibility = View.VISIBLE
    }

    private fun closeSettings() {
        saveSettings()
        hideKeyboard()
        binding.settingsOverlay.visibility = View.GONE
        phase = Phase.SCANNING
    }

    private fun saveSettings() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("ip", binding.ipInput.text.toString().trim())
            .putString("port", binding.portInput.text.toString().trim())
            .putString("pin", binding.pinInput.text.toString().trim())
            .putBoolean("phoneQty", binding.phoneQtySwitch.isChecked)
            .apply()
    }

    private fun saveAndTest() {
        saveSettings()
        hideKeyboard()
        binding.settingsStatus.text = "Łączę z komputerem..."
        binding.settingsStatus.setTextColor(COLOR_SECONDARY)
        request("PING", "", PING_TIMEOUT_MS) { r ->
            if (!r.ok) {
                setConnection(CONN_FAIL)
                binding.settingsStatus.text = r.error
                binding.settingsStatus.setTextColor(COLOR_RED)
                feedback(false)
            } else if (r.f.getOrNull(0) == "OK") {
                setConnection(CONN_OK)
                val com = r.f.getOrNull(2) == "COM"
                binding.settingsStatus.text = if (com) {
                    "Połączono. Odbiornik widzi Excela z bazą, więc karta produktu będzie działać."
                } else {
                    "Połączono, ale odbiornik nie widzi otwartego Excela z arkuszem \"Baza\". Kody będą wpisywane, bez karty produktu. Otwórz plik w Excelu na komputerze i kliknij Zapisz i testuj ponownie."
                }
                binding.settingsStatus.setTextColor(if (com) COLOR_GREEN else COLOR_AMBER)
                feedback(true)
            } else {
                setConnection(CONN_FAIL)
                binding.settingsStatus.text = "Komputer odrzucił połączenie: ${r.f.getOrNull(1) ?: "sprawdź PIN"}."
                binding.settingsStatus.setTextColor(COLOR_RED)
                feedback(false)
            }
        }
    }

    private fun setConnection(state: Int) {
        when (state) {
            CONN_OK -> {
                binding.statusChip.text = "● Połączono"
                binding.statusChip.setTextColor(COLOR_GREEN)
            }
            CONN_FAIL -> {
                binding.statusChip.text = "● Brak połączenia"
                binding.statusChip.setTextColor(COLOR_RED)
            }
            CONN_UNKNOWN -> {
                binding.statusChip.text = "● Gotowy"
                binding.statusChip.setTextColor(COLOR_SECONDARY)
            }
            else -> {
                binding.statusChip.text = "● Nie skonfigurowano"
                binding.statusChip.setTextColor(COLOR_SECONDARY)
            }
        }
    }

    // ------------------------------------------------------------------ dźwięk i wibracja

    private fun feedback(ok: Boolean) {
        tone?.startTone(if (ok) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_SUP_ERROR, if (ok) 140 else 380)
        vibrate(if (ok) 60L else 280L)
    }

    private fun feedbackDone() {
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 260)
        vibrate(120L)
    }

    private fun vibrate(ms: Long) {
        runCatching {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        analysisExecutor.shutdown()
        netExecutor.shutdown()
        runCatching { scanner.close() }
        runCatching { tone?.release() }
    }

    companion object {
        private const val PREFS = "cfg"
        private const val DEFAULT_PORT = 5599
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val PING_TIMEOUT_MS = 6000
        private const val SCAN_TIMEOUT_MS = 6000
        private const val QTY_TIMEOUT_MS = 20000
        private const val CANCEL_TIMEOUT_MS = 4000
        private const val MIN_GAP_MS = 1500L
        private const val SAME_CODE_GAP_MS = 3500L

        private const val CONN_NONE = 0
        private const val CONN_OK = 1
        private const val CONN_FAIL = 2
        private const val CONN_UNKNOWN = 3

        private val COLOR_WHITE = Color.WHITE
        private val COLOR_SECONDARY = Color.parseColor("#B0BEC5")
        private val COLOR_GREEN = Color.parseColor("#66BB6A")
        private val COLOR_RED = Color.parseColor("#EF5350")
        private val COLOR_AMBER = Color.parseColor("#FFB300")
        private val COLOR_BLUE = Color.parseColor("#42A5F5")
    }
}
