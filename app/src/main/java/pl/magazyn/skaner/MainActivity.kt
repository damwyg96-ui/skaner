package pl.magazyn.skaner

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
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
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Skaner kodów kreskowych -> komputer (Wi-Fi), wersja 3.
 *
 * Aplikacja skanuje kod aparatem i wysyła go do programu "odbiornik" na komputerze, który:
 *  - wpisuje kod (z Enterem) w aktywną komórkę Excela,
 *  - odsyła nazwę i stan produktu (karta na ekranie telefonu),
 *  - na życzenie przyjmuje ilość wpisaną na telefonie i wstawia ją w pole Ilość w Excelu.
 *
 * Protokół (jedna linia na żądanie, pola oddzielone tabulatorem w odpowiedzi):
 *   żądanie:  PIN|POLECENIE|treść
 *             POLECENIE = PING, SCAN, QTY, CANCEL, MODE, SEARCH, SELECT, ADDPROD, GETPROD, EDITPROD, UNDOINFO, UNDO,
 *                         LISTALL, ASSIGNCODE, ZEROINFO, ZEROALL (od protokołu 6 / odbiornika 3.3),
 *                         SAVE (od protokołu 7 / odbiornika 3.3.2: zapis pliku Excela; odpowiedź OK<TAB>SAVED<TAB>tekst)
 *   odpowiedź: OK<TAB>FOUND<TAB>tryb<TAB>nazwa<TAB>stan<TAB>j.m<TAB>cena<TAB>vat
 *              OK<TAB>NOTFOUND<TAB>tryb | OK<TAB>TYPED | OK<TAB>DONE<TAB>tekst
 *              OK<TAB>PING<TAB>COM/NOCOM<TAB>arkusz<TAB>wersja protokołu<TAB>wersja makr[<TAB>zapisany 1/0<TAB>godzina zapisu<TAB>operacje bez zapisu]
 *              OK<TAB>MODE<TAB>ADD/REMOVE | OK<TAB>LIST<TAB>ile<TAB>(wiersz,nazwa,stan,j.m,cena,vat)*
 *              OK<TAB>ADDED<TAB>tekst | OK<TAB>UNDOINFO<TAB>opis | OK<TAB>NOUNDO | OK<TAB>UNDONE<TAB>tekst
 *              OK<TAB>PLIST<TAB>od<TAB>następny<TAB>ile<TAB>(wiersz,kod,nazwa,stan,j.m,cena,vat,symbol,alias)* | OK<TAB>STALE<TAB>tekst
 *              OK<TAB>ASSIGNED<TAB>tekst | OK<TAB>ZEROINFO<TAB>ile<TAB>wartość | OK<TAB>ZEROED<TAB>tekst
 *              BUSY<TAB>WAITING|EXCEL|FOCUS | ERR<TAB>komunikat
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private enum class Phase { SCANNING, BUSY, CARD, SETTINGS, OVERLAY }

    /** Rodzaj karty na dole: sama informacja, ilość, cofanie albo propozycja dodania nowego produktu. */
    private enum class CardKind { INFO, QTY, UNDO, NEWPROD, EXISTS }

    private class Reply(val ok: Boolean, val f: List<String>, val error: String)

    private var phase = Phase.SCANNING
    private var camera: Camera? = null
    private var torchOn = false

    private var currentMode = "OTHER"
    private var currentName = ""
    private var currentUnit = ""
    private var cardKind = CardKind.INFO
    private var pendingCode = ""
    private var serverSheet = ""
    private var receiverProto = -1
    private var pollInFlight = false
    private var selectedVat = 23
    private var currentRow = 0
    private var canEditCurrent = false
    private enum class SearchMode { PICK, EDIT, ASSIGN }
    private var searchMode = SearchMode.PICK
    private var assignCode = ""              // kod zeskanowany, do którego szukamy produktu (tryb ASSIGN)
    private var noCodeOnly = false
    private var shownCount = 0
    private var lastHits: List<Hit> = emptyList()
    private var searchNotice = ""            // komunikat nad wynikami (np. "lista była nieaktualna"), znika po wpisaniu czegoś
    private var suppressWatcher = false
    /** Otwarte okienko potwierdzenia (przypisanie kodu / zerowanie) - testy na emulatorze klikają jego przyciski. */
    @Volatile
    internal var openDialog: AlertDialog? = null
    // kopia Bazy na telefonie
    private var products: List<Product> = emptyList()
    private var index: ProductIndex? = null
    private var cacheKey = ""
    private var lastSyncAt = 0L
    private var lastSyncTryAt = 0L
    private var syncing = false
    private var syncGen = 0
    private var syncError = ""
    private var listDirty = false
    private var formEditRow = 0          // 0 = formularz nowego produktu, >= 2 = edycja wiersza z Bazy
    private var formOrigName = ""
    private val vatChips = ArrayList<TextView>()
    private var lastFound: List<Discovery.Found> = emptyList()

    private var lastCode = ""
    private var lastSentAt = 0L

    private val recent = ArrayList<String>()
    private val handler = Handler(Looper.getMainLooper())
    private val hideCardRunnable = Runnable { hideCard() }
    private val searchRunnable = Runnable { if (binding.searchOverlay.visibility == View.VISIBLE && liveSearch()) renderLocalResults() }
    private val pollRunnable = object : Runnable {
        override fun run() {
            pollOnce()
            handler.postDelayed(this, POLL_MS)
        }
    }

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val netExecutor = Executors.newSingleThreadExecutor()
    private val discoveryExecutor = Executors.newSingleThreadExecutor()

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
        selectedVat = prefs.getInt("lastVat", 23)

        setConnection(if (binding.ipInput.text.isNullOrBlank()) CONN_NONE else CONN_UNKNOWN)
        loadCacheIfNeeded()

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
        binding.confirmBtn.setOnClickListener { onConfirmClicked() }
        binding.cancelBtn.setOnClickListener { cancelCard() }

        binding.modeAddBtn.setOnClickListener { switchMode("ADD") }
        binding.modeRemoveBtn.setOnClickListener { switchMode("REMOVE") }
        binding.modeNewBtn.setOnClickListener { switchMode("NEWPROD") }
        renderMode()

        binding.searchBtn.setOnClickListener { openSearch(SearchMode.PICK) }
        binding.editSearchBtn.setOnClickListener { openSearch(SearchMode.EDIT) }
        binding.editBtn.setOnClickListener { onExtraClicked() }
        binding.undoBtn.setOnClickListener { startUndo() }
        binding.saveNowBtn.setOnClickListener { doSaveNow() }
        binding.searchGoBtn.setOnClickListener { onSearchGo() }
        binding.searchCloseBtn.setOnClickListener { closeSearch() }
        binding.noCodeChip.setOnClickListener { toggleNoCode() }
        binding.refreshChip.setOnClickListener {
            searchNotice = ""
            if (syncing) return@setOnClickListener
            if (receiverProto in 0..5) return@setOnClickListener
            syncProducts()
        }
        binding.zeroBtn.setOnClickListener { startZero() }
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = onSearchTextChanged()
        })
        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                onSearchGo()
                true
            } else {
                false
            }
        }

        buildNewProductChips()
        binding.npAddBtn.setOnClickListener { addNewProduct() }
        binding.npCancelBtn.setOnClickListener { closeNewProduct() }
        binding.findBtn.setOnClickListener { findComputers() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.settingsOverlay.visibility == View.VISIBLE -> closeSettings()
                    binding.searchOverlay.visibility == View.VISIBLE -> closeSearch()
                    binding.newProdOverlay.visibility == View.VISIBLE -> closeNewProduct()
                    binding.cardGroup.visibility == View.VISIBLE && phase == Phase.CARD -> cancelCard()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        if (binding.ipInput.text.isNullOrBlank()) {
            openSettings()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    // ------------------------------------------------------------------ stan połączenia i tryb (odpytywanie PING)

    private fun pollOnce() {
        if (!pollingEnabled || phase != Phase.SCANNING || pollInFlight) return
        if (binding.ipInput.text.isNullOrBlank()) return
        pollInFlight = true
        request("PING", "", POLL_TIMEOUT_MS) { r ->
            pollInFlight = false
            applyPing(r)
        }
    }

    private fun applyPing(r: Reply) {
        if (!r.ok || r.f.getOrNull(0) != "OK") {
            setConnection(CONN_FAIL)
            return
        }
        setConnection(CONN_OK)
        receiverProto = r.f.getOrNull(4)?.toIntOrNull() ?: 2
        val sheet = r.f.getOrNull(3)
        val excelSeen = r.f.getOrNull(2) == "COM"
        if (receiverProto >= 6 && excelSeen) maybeBackgroundSync()
        updateSaveInfo(excelSeen, r.f.getOrNull(6), r.f.getOrNull(7), r.f.getOrNull(8)?.toIntOrNull() ?: 0)
        // "NONE" przy działającym Excelu = chwilowo zajęty (edycja komórki) - zostaw poprzedni tryb
        if (sheet == "ADD" || sheet == "REMOVE" || sheet == "NEWPROD" || sheet == "OTHER" || (sheet == "NONE" && !excelSeen)) {
            serverSheet = sheet
            renderMode()
        }
    }

    // ------------------------------------------------------------------ stan zapisu pliku w Excelu (od protokołu 7)

    /**
     * Wiersz "Zapisano o ..." / "NIEZAPISANE ..." z przyciskiem "Zapisz teraz". Excel zapisuje plik w tle po kilku sekundach ciszy,
     * więc telefon pokazuje, czy ostatnie operacje już trafiły do pliku. Pola z PING: zapisany (1/0/puste = Excel zajęty),
     * godzina ostatniego zapisu pliku, liczba operacji z telefonu czekających na zapis.
     */
    private fun updateSaveInfo(excelSeen: Boolean, saved: String?, last: String?, ops: Int) {
        if (receiverProto < 7 || !excelSeen) {
            binding.saveRow.visibility = View.GONE
            return
        }
        when (saved) {
            "1" -> showSaveInfo(if (last.isNullOrBlank()) "✔ Plik zapisany" else "✔ Zapisano o $last", COLOR_GREEN)
            "0" -> {
                val sb = StringBuilder("● NIEZAPISANE")
                if (ops > 0) sb.append(" ($ops oper.)")
                if (!last.isNullOrBlank()) sb.append(" · ostatni zapis $last")
                showSaveInfo(sb.toString(), COLOR_AMBER)
            }
            else -> { /* Excel chwilowo zajęty - zostaje poprzedni napis */ }
        }
    }

    private fun showSaveInfo(text: String, color: Int) {
        binding.saveRow.visibility = View.VISIBLE
        binding.saveInfo.text = text
        binding.saveInfo.setTextColor(color)
    }

    /** Przycisk "Zapisz teraz": komputer zapisuje plik Excela od razu (kilka sekund) i odpowiada godziną zapisu. */
    private fun doSaveNow() {
        if (phase != Phase.SCANNING) return
        phase = Phase.BUSY
        binding.saveNowBtn.isEnabled = false
        binding.saveInfo.setTextColor(COLOR_SECONDARY)
        binding.saveInfo.text = "Zapisuję plik…"
        request("SAVE", "", SAVE_TIMEOUT_MS) { r ->
            binding.saveNowBtn.isEnabled = true
            phase = Phase.SCANNING
            val f = r.f
            if (r.ok && f.getOrNull(0) == "OK" && f.getOrNull(1) == "SAVED") {
                setConnection(CONN_OK)
                val t = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Plik zapisany."
                showSaveInfo("✔ $t", COLOR_GREEN)
                feedbackDone()
            } else {
                if (!r.ok) setConnection(CONN_FAIL)
                val msg = when {
                    !r.ok -> r.error
                    f.getOrNull(0) == "BUSY" -> busyText(f.getOrNull(1))
                    else -> friendlyErr(f.getOrNull(1))
                }
                showSaveInfo("Nie zapisano pliku", COLOR_RED)
                showCard("BŁĄD", COLOR_RED, "Nie zapisano pliku", msg)
                feedback(false)
                hideCardLater(7000)
            }
        }
    }

    private fun updateSheet(mode: String?) {
        if (mode == "ADD" || mode == "REMOVE" || mode == "NEWPROD") {
            serverSheet = mode
            renderMode()
        }
    }

    private fun renderMode() {
        val add = serverSheet == "ADD"
        val remove = serverSheet == "REMOVE"
        val newProd = serverSheet == "NEWPROD"
        binding.modeAddBtn.setBackgroundResource(if (add) R.drawable.bg_btn_green else R.drawable.bg_chip)
        binding.modeRemoveBtn.setBackgroundResource(if (remove) R.drawable.bg_btn_red else R.drawable.bg_chip)
        binding.modeNewBtn.setBackgroundResource(if (newProd) R.drawable.bg_btn_blue else R.drawable.bg_chip)
        binding.modeAddBtn.setTextColor(if (add) COLOR_WHITE else COLOR_SECONDARY)
        binding.modeRemoveBtn.setTextColor(if (remove) COLOR_WHITE else COLOR_SECONDARY)
        binding.modeNewBtn.setTextColor(if (newProd) COLOR_WHITE else COLOR_SECONDARY)
        binding.idleHint.text = if (newProd) "Nowy produkt: zeskanuj jego kod albo dotknij NOWY PRODUKT" else "Skieruj aparat na kod kreskowy"
    }

    private fun switchMode(mode: String) {
        if (phase != Phase.SCANNING) return
        phase = Phase.BUSY
        request("MODE", mode, MODE_TIMEOUT_MS) { r ->
            phase = Phase.SCANNING
            if (!r.ok) {
                setConnection(CONN_FAIL)
                showCard("BŁĄD", COLOR_RED, "Nie przełączono trybu", r.error)
                feedback(false)
                hideCardLater(5000)
            } else if (r.f.getOrNull(0) == "OK" && r.f.getOrNull(1) == "MODE") {
                setConnection(CONN_OK)
                serverSheet = r.f.getOrNull(2) ?: mode
                renderMode()
                feedback(true)
                if (serverSheet == "NEWPROD") openNewProduct("")   // Excel jest już na arkuszu "Nowy produkt" (B3)
            } else if (r.f.getOrNull(0) == "BUSY") {
                showCard("CZEKAJ", COLOR_AMBER, "Nie przełączono trybu", busyText(r.f.getOrNull(1)))
                feedback(false)
                hideCardLater(5000)
            } else {
                val msg = if (mode == "NEWPROD" && receiverProto in 0..4) {
                    "Na komputerze działa starsza wersja odbiornika. Zainstaluj odbiornik w wersji 3.2."
                } else {
                    friendlyErr(r.f.getOrNull(1))
                }
                showCard("BŁĄD", COLOR_RED, "Nie przełączono trybu", msg)
                feedback(false)
                hideCardLater(6000)
            }
        }
    }

    private fun busyText(kind: String?): String = when (kind) {
        "WAITING" -> "Najpierw wpisz ilość poprzedniego produktu (kursor czeka w polu Ilość na komputerze)."
        "FOCUS" -> "Na komputerze aktywne jest inne okno niż Excel. Kliknij w Excela i spróbuj ponownie."
        else -> "Excel jest zajęty (edycja komórki albo otwarte okno dialogowe). Zamknij je i spróbuj ponownie."
    }

    private fun friendlyErr(msg: String?): String {
        if (msg == null) return "Sprawdź PIN w ustawieniach."
        if (msg.startsWith("Nieznane polecenie")) return "Odbiornik na komputerze jest w starej wersji. Zainstaluj odbiornik w wersji 3."
        return msg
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
        if (phase == Phase.OVERLAY && binding.newProdOverlay.visibility == View.VISIBLE) {
            fillCodeFromScan(code)
            return
        }
        if (phase != Phase.SCANNING) return
        val now = System.currentTimeMillis()
        if (now - lastSentAt < MIN_GAP_MS) return
        if (code == lastCode && now - lastSentAt < SAME_CODE_GAP_MS) return

        sendScan(code)
    }

    private fun sendScan(code: String) {
        phase = Phase.BUSY
        lastCode = code
        lastSentAt = System.currentTimeMillis()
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
                    updateSheet(f.getOrNull(2))
                    if (f.getOrNull(2) == "NEWPROD") {
                        // tryb Nowy produkt: od razu formularz z zeskanowanym kodem
                        feedback(true)
                        openNewProduct(code)
                        return
                    }
                    feedback(false)
                    addRecent("Nie znaleziono: $code")
                    if (receiverProto in 0..2) {
                        // stary odbiornik wpisał kod w Excela i pokazał tam własne pytanie
                        showCard(
                            "NIE MA W BAZIE", COLOR_RED, "Kod: $code",
                            "Na komputerze pojawiło się pytanie o dodanie produktu. Odpowiedz tam (OK = dodaj, Anuluj = rezygnacja)."
                        )
                        phase = Phase.SCANNING
                        hideCardLater(6000)
                    } else {
                        pendingCode = code
                        showCard(
                            "NIE MA W BAZIE", COLOR_RED, "Kod: $code",
                            "Nie ma takiego produktu w bazie. Dodać go jako nowy?",
                            kind = CardKind.NEWPROD, confirmLabel = "DODAJ NOWY PRODUKT"
                        )
                        phase = Phase.CARD
                    }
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
                showCard("CZEKAJ", COLOR_AMBER, "Kod nie został wpisany", busyText(f.getOrNull(1)))
                feedback(false)
                phase = Phase.SCANNING
                hideCardLater(5000)
            }
            else -> {
                showCard("BŁĄD", COLOR_RED, "Komputer odrzucił kod", friendlyErr(f.getOrNull(1)))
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
            if (price.isNotEmpty()) append("   ·   cena netto: ").append(price).append(" zł")
            if (vat.isNotEmpty()) append("   ·   VAT ").append(vat)
        }

        if (mode == "NEWPROD") {
            // tryb Nowy produkt: kod jest już w bazie - nic nie wpisujemy, można go tylko edytować
            currentName = name
            currentRow = f.getOrNull(8)?.toIntOrNull() ?: 0
            canEditCurrent = currentRow >= 2
            updateSheet(mode)
            feedback(false)
            showCard("JUŻ JEST W BAZIE", COLOR_AMBER, name, info, kind = CardKind.EXISTS, confirmLabel = "EDYTUJ PRODUKT")
            phase = Phase.CARD
            return
        }

        currentMode = mode
        currentName = name
        currentUnit = unit
        currentRow = f.getOrNull(8)?.toIntOrNull() ?: 0
        canEditCurrent = currentRow >= 2
        updateSheet(mode)
        feedback(true)

        val phoneQty = binding.phoneQtySwitch.isChecked
        if (phoneQty && (mode == "ADD" || mode == "REMOVE")) {
            val remove = mode == "REMOVE"
            showCard(
                if (remove) "USUWANIE" else "DODAWANIE",
                if (remove) COLOR_RED else COLOR_GREEN,
                name, info,
                kind = CardKind.QTY,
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
        // Excel odrzuca ułamki dla sztuk (i wyświetla okno na komputerze) - lepiej zatrzymać to już na telefonie
        val fractionalUnit = currentUnit.trim().lowercase(Locale.ROOT) in FRACTIONAL_UNITS
        if (!fractionalUnit && q != Math.floor(q)) {
            binding.infoView.text = "Dla j.m. \"${currentUnit.ifBlank { "szt." }}\" wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m)."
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
            // Komputer podaje nowy stan w potwierdzeniu "(było X, jest Y)" - poprawiamy tylko ten jeden produkt na liście
            // zamiast pobierać całą listę od nowa. Gdy się nie uda, lista zostanie odświeżona przy najbliższej okazji.
            if (!applyLocalStock(currentRow, text)) listDirty = true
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
                else -> friendlyErr(f.getOrNull(1) ?: "Nie udało się zapisać ilości.")
            }
            binding.infoView.text = msg
            binding.infoView.setTextColor(COLOR_RED)
            feedback(false)
        }
    }

    private fun cancelCard() {
        if (cardKind == CardKind.QTY && phase == Phase.CARD) {
            // Wyczyść oczekujący kod w Excelu (nie czekamy na odpowiedź).
            request("CANCEL", "", CANCEL_TIMEOUT_MS) { }
        }
        hideCard()
    }

    private fun setCardButtonsEnabled(enabled: Boolean) {
        binding.confirmBtn.isEnabled = enabled
        binding.cancelBtn.isEnabled = enabled
        binding.editBtn.isEnabled = enabled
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
        kind: CardKind = CardKind.INFO,
        unit: String = "",
        confirmLabel: String = "",
        confirmRed: Boolean = false
    ) {
        handler.removeCallbacks(hideCardRunnable)
        cardKind = kind
        val showQty = kind == CardKind.QTY
        val showButtons = kind != CardKind.INFO
        binding.idleGroup.visibility = View.GONE
        binding.cardGroup.visibility = View.VISIBLE
        binding.modeChip.text = chip
        binding.modeChip.setTextColor(chipColor)
        binding.nameView.text = title
        binding.infoView.text = info
        binding.infoView.setTextColor(COLOR_SECONDARY)
        binding.infoView.visibility = if (info.isEmpty()) View.GONE else View.VISIBLE

        binding.qtyRow.visibility = if (showQty) View.VISIBLE else View.GONE
        val btnVis = if (showButtons) View.VISIBLE else View.GONE
        binding.confirmBtn.visibility = btnVis
        binding.cancelBtn.visibility = btnVis
        if (showQty) binding.unitView.text = unit
        val canAssign = kind == CardKind.NEWPROD && receiverProto >= 6 && pendingCode.isNotEmpty()
        binding.editBtn.text = if (canAssign) "Przypisz do istniejącego produktu" else "Edytuj produkt"
        binding.editBtn.visibility = if ((kind == CardKind.QTY && canEditCurrent) || canAssign) View.VISIBLE else View.GONE
        if (showButtons) {
            binding.confirmBtn.text = confirmLabel
            binding.confirmBtn.setBackgroundResource(if (confirmRed) R.drawable.bg_btn_red else R.drawable.bg_btn_green)
            setCardButtonsEnabled(true)
        }
    }

    /** Trzeci przycisk karty: "Edytuj produkt" (karta z ilością) albo "Przypisz do istniejącego produktu" (nieznany kod). */
    private fun onExtraClicked() {
        if (cardKind == CardKind.NEWPROD) startAssign() else editFromCard()
    }

    private fun onConfirmClicked() {
        when (cardKind) {
            CardKind.QTY -> confirmQty()
            CardKind.UNDO -> doUndo()
            CardKind.NEWPROD -> openNewProduct(pendingCode)
            CardKind.EXISTS -> editFromCard()
            CardKind.INFO -> {}
        }
    }

    private fun hideCard() {
        handler.removeCallbacks(hideCardRunnable)
        cardKind = CardKind.INFO
        binding.cardGroup.visibility = View.GONE
        binding.idleGroup.visibility = View.VISIBLE
        hideKeyboard()
        if (phase != Phase.SETTINGS && phase != Phase.OVERLAY) phase = Phase.SCANNING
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

    // ------------------------------------------------------------------ cofnij ostatnią operację

    private fun startUndo() {
        if (phase != Phase.SCANNING) return
        phase = Phase.BUSY
        request("UNDOINFO", "", UNDO_TIMEOUT_MS) { r -> onUndoInfo(r) }
    }

    private fun onUndoInfo(r: Reply) {
        if (!r.ok) {
            setConnection(CONN_FAIL)
            showCard("BŁĄD", COLOR_RED, "Nie udało się sprawdzić historii", r.error)
            feedback(false)
            phase = Phase.SCANNING
            hideCardLater(6000)
            return
        }
        setConnection(CONN_OK)
        val f = r.f
        if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "NOUNDO") {
            showCard("COFNIJ", COLOR_AMBER, "Nie ma czego cofać", "W historii nie ma operacji do cofnięcia.")
            phase = Phase.SCANNING
            hideCardLater(3500)
        } else if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "UNDOINFO") {
            showCard(
                "COFNIJ OSTATNIĄ OPERACJĘ", COLOR_AMBER, "Cofnąć tę operację?", f.getOrNull(2) ?: "",
                kind = CardKind.UNDO, confirmLabel = "COFNIJ", confirmRed = true
            )
            phase = Phase.CARD
        } else if (f.getOrNull(0) == "BUSY") {
            showCard("CZEKAJ", COLOR_AMBER, "Nie można cofnąć", busyText(f.getOrNull(1)))
            feedback(false)
            phase = Phase.SCANNING
            hideCardLater(5000)
        } else {
            showCard("BŁĄD", COLOR_RED, "Nie można cofnąć", friendlyErr(f.getOrNull(1)))
            feedback(false)
            phase = Phase.SCANNING
            hideCardLater(8000)
        }
    }

    private fun doUndo() {
        if (phase != Phase.CARD || cardKind != CardKind.UNDO) return
        phase = Phase.BUSY
        setCardButtonsEnabled(false)
        request("UNDO", "", UNDO_TIMEOUT_MS) { r ->
            setCardButtonsEnabled(true)
            val f = r.f
            if (r.ok && f.getOrNull(0) == "OK" && f.getOrNull(1) == "UNDONE") {
                setConnection(CONN_OK)
                val text = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Cofnięto ostatnią operację."
                markListDirty()     // cofnięcie zmienia stan (albo usuwa nowy produkt) - tekst nie podaje nowego stanu, więc odświeżamy listę
                showCard("COFNIĘTO", COLOR_AMBER, text, "")
                addRecent(text)
                feedbackDone()
                phase = Phase.SCANNING
                lastSentAt = System.currentTimeMillis()
                hideCardLater(3500)
            } else {
                if (!r.ok) setConnection(CONN_FAIL)
                phase = Phase.CARD
                binding.infoView.visibility = View.VISIBLE
                binding.infoView.text = when {
                    !r.ok -> r.error
                    f.getOrNull(0) == "BUSY" -> busyText(f.getOrNull(1))
                    else -> friendlyErr(f.getOrNull(1))
                }
                binding.infoView.setTextColor(COLOR_RED)
                feedback(false)
            }
        }
    }

    // ------------------------------------------------------------------ lista produktów na telefonie (kopia Bazy)

    private fun currentHost(): String = binding.ipInput.text.toString().trim()

    private fun currentPort(): Int = binding.portInput.text.toString().trim().toIntOrNull() ?: DEFAULT_PORT

    private fun cacheFile(): File? {
        val host = currentHost()
        return if (host.isEmpty()) null else File(filesDir, ProductSync.cacheFileName(host, currentPort()))
    }

    /** Wczytuje zapamiętaną listę dla bieżącego komputera (po zmianie adresu w ustawieniach - listę innego komputera). */
    private fun loadCacheIfNeeded() {
        val key = currentHost() + ":" + currentPort()
        if (key == cacheKey) return
        cacheKey = key
        syncGen++          // porcja w drodze z poprzedniego komputera zostanie zignorowana
        syncing = false
        products = emptyList()
        index = null
        lastSyncAt = 0L
        listDirty = false
        val file = cacheFile() ?: return
        val list = ProductSync.load(file)
        if (list.isNotEmpty()) {
            products = list
            index = ProductIndex(list)
        }
    }

    private fun syncProducts() {
        if (receiverProto in 0..5 || syncing || currentHost().isEmpty()) return
        loadCacheIfNeeded()
        syncing = true
        syncError = ""
        lastSyncTryAt = System.currentTimeMillis()
        syncChunk(2, ArrayList(), ++syncGen)
        renderFilterChips()
    }

    /** Lista jest pobierana porcjami, każda to osobne żądanie - skanowanie nie czeka na całość. */
    private fun syncChunk(from: Int, acc: ArrayList<ProductSync.Chunk>, gen: Int) {
        request("LISTALL", from.toString(), LISTALL_TIMEOUT_MS) { r ->
            if (gen != syncGen) return@request
            val f = r.f
            val chunk = if (r.ok) ProductSync.parseChunk(f) else null
            if (chunk == null) {
                syncing = false
                syncError = when {
                    !r.ok -> r.error
                    f.getOrNull(0) == "BUSY" -> busyText(f.getOrNull(1))
                    f.getOrNull(0) == "ERR" -> friendlyErr(f.getOrNull(1))
                    else -> "Odpowiedź komputera z listą produktów jest uszkodzona."
                }
                if (!r.ok) setConnection(CONN_FAIL)
                onSyncFinished()
                return@request
            }
            setConnection(CONN_OK)
            acc.add(chunk)
            if (chunk.next == 0) {
                finishSync(acc)
            } else if (chunk.next > from && acc.size < MAX_LIST_CHUNKS) {
                syncChunk(chunk.next, acc, gen)
            } else {
                syncing = false
                syncError = "Lista produktów jest dłuższa niż oczekiwano. Odśwież jeszcze raz."
                onSyncFinished()
            }
        }
    }

    private fun finishSync(acc: List<ProductSync.Chunk>) {
        val merged = ProductSync.merge(acc)
        syncing = false
        if (merged.isEmpty() && products.isNotEmpty()) {
            // pusta lista przy niepustej kopii to raczej błąd (np. otwarty zły plik) - nie kasujemy kopii
            syncError = "Komputer przysłał pustą listę produktów (czy otwarty jest plik z bazą?). Zostawiam poprzednią."
            onSyncFinished()
            return
        }
        products = merged
        index = ProductIndex(merged)
        lastSyncAt = System.currentTimeMillis()
        listDirty = false
        syncError = ""
        val file = cacheFile()
        if (file != null) netExecutor.execute { runCatching { ProductSync.save(file, merged) } }
        onSyncFinished()
    }

    private fun onSyncFinished() {
        renderFilterChips()
        if (binding.searchOverlay.visibility == View.VISIBLE && liveSearch()) renderLocalResults()
    }

    /**
     * Po własnej operacji ilościowej: wpisuje nowy stan ("jest Y" z potwierdzenia komputera) w jeden produkt na liście
     * i w indeksie szukania, i zapisuje listę w pamięci telefonu. Zwraca false, gdy nie udało się ustalić stanu albo produktu
     * nie ma na liście - wtedy wołający oznacza listę jako nieaktualną.
     */
    private fun applyLocalStock(row: Int, confirmation: String): Boolean {
        val stock = StockText.after(confirmation) ?: return false
        if (row < 2) return false
        val i = products.indexOfFirst { it.row == row }
        if (i < 0) return false
        if (products[i].stock != stock) {
            val updated = ArrayList(products)
            updated[i] = updated[i].copy(stock = stock)
            products = updated
            index?.updateStock(row, stock)
            val file = cacheFile()
            if (file != null) netExecutor.execute { runCatching { ProductSync.save(file, updated) } }
        }
        return true
    }

    /** Po zmianach w Bazie zrobionych z tego telefonu lista jest odświeżana od razu (w tle). */
    private fun markListDirty() {
        listDirty = true
        if (receiverProto >= 6) syncProducts()
    }

    private fun maybeBackgroundSync() {
        if (syncing) return
        if (System.currentTimeMillis() - lastSyncTryAt < SYNC_RETRY_MS) return
        loadCacheIfNeeded()
        if (index == null || listDirty) syncProducts()
    }

    // ------------------------------------------------------------------ szukanie produktu

    /** Szukanie na telefonie: odbiornik 3.3+ albo (zanim komputer odpowie na PING) kopia listy zapamiętana wcześniej. */
    private fun liveSearch(): Boolean = receiverProto >= 6 || (receiverProto < 0 && index != null)

    private fun openSearch(mode: SearchMode, code: String = "") {
        if (phase != Phase.SCANNING) return
        if (mode == SearchMode.PICK && serverSheet == "NEWPROD") {
            // wybór produktu z listy wpisuje go w Skanowanie/Usuwanie - w arkuszu Nowy produkt to nie ma sensu
            showCard("WYBIERZ TRYB", COLOR_AMBER, "Szukanie działa w trybie Dodawanie lub Usuwanie", "Dotknij DODAWANIE albo USUWANIE na górze ekranu.")
            hideCardLater(5000)
            return
        }
        phase = Phase.OVERLAY
        searchMode = mode
        assignCode = code
        searchNotice = ""
        val live = liveSearch()
        noCodeOnly = live && mode == SearchMode.ASSIGN
        binding.searchTitle.text = when (mode) {
            SearchMode.EDIT -> "Edytuj produkt"
            SearchMode.ASSIGN -> "Przypisz kod do produktu"
            SearchMode.PICK -> if (live) "Szukaj produktu" else "Szukaj produktu po nazwie"
        }
        binding.searchHint.text = when (mode) {
            SearchMode.EDIT -> "Wpisz fragment nazwy i dotknij produktu, który chcesz edytować (zmienisz nazwę, kod, ilość, jednostkę, VAT i cenę)."
            SearchMode.ASSIGN -> "Kod $code nie ma jeszcze produktu. Znajdź w bazie produkt, do którego ma należeć, i dotknij go. Nic się nie zmieni, dopóki nie potwierdzisz."
            SearchMode.PICK -> if (live) {
                "Wpisz nazwę (wielkość liter i polskie znaki nie mają znaczenia) albo końcówkę kodu."
            } else {
                "Dla towarów bez kodu kreskowego (np. wędliny na wagę). Wpisz fragment nazwy, polskie znaki nie są potrzebne."
            }
        }
        suppressWatcher = true
        binding.searchInput.setText("")
        suppressWatcher = false
        binding.searchStatus.text = ""
        binding.searchStatus.setTextColor(COLOR_SECONDARY)
        binding.searchResults.removeAllViews()
        lastHits = emptyList()
        shownCount = 0
        binding.searchFilterRow.visibility = if (live) View.VISIBLE else View.GONE
        binding.searchOverlay.visibility = View.VISIBLE
        binding.searchInput.requestFocus()
        showKeyboard(binding.searchInput)
        if (live) {
            loadCacheIfNeeded()
            val stale = System.currentTimeMillis() - lastSyncAt > SYNC_MIN_AGE_MS
            if (!syncing && (index == null || listDirty || stale)) syncProducts()
            renderFilterChips()
            renderLocalResults()
        }
    }

    private fun closeSearch() {
        handler.removeCallbacks(searchRunnable)
        hideKeyboard()
        binding.searchOverlay.visibility = View.GONE
        phase = Phase.SCANNING
    }

    private fun onSearchGo() {
        if (liveSearch()) {
            handler.removeCallbacks(searchRunnable)
            hideKeyboard()
            renderLocalResults()
        } else {
            runSearchLegacy()
        }
    }

    private fun onSearchTextChanged() {
        if (suppressWatcher || !liveSearch()) return
        searchNotice = ""
        handler.removeCallbacks(searchRunnable)
        handler.postDelayed(searchRunnable, SEARCH_DEBOUNCE_MS)
    }

    private fun toggleNoCode() {
        if (!liveSearch()) return
        noCodeOnly = !noCodeOnly
        renderFilterChips()
        renderLocalResults()
    }

    private fun renderFilterChips() {
        binding.noCodeChip.setBackgroundResource(if (noCodeOnly) R.drawable.bg_btn_green else R.drawable.bg_chip)
        binding.noCodeChip.setTextColor(if (noCodeOnly) COLOR_WHITE else COLOR_SECONDARY)
        binding.refreshChip.text = when {
            syncing -> "Odświeżam listę..."
            lastSyncAt > 0 -> "Odśwież · lista z " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lastSyncAt))
            else -> "Odśwież listę"
        }
    }

    private fun setStatus(text: String, color: Int = COLOR_SECONDARY) {
        binding.searchStatus.text = if (searchNotice.isEmpty()) text else searchNotice + "\n" + text
        binding.searchStatus.setTextColor(if (searchNotice.isEmpty()) color else COLOR_AMBER)
    }

    /** Szukanie na liście z telefonu - działa od razu przy pisaniu, bez pytania komputera. */
    private fun renderLocalResults() {
        val idx = index
        binding.searchResults.removeAllViews()
        lastHits = emptyList()
        shownCount = 0
        if (idx == null) {
            if (syncing) {
                setStatus("Pobieram listę produktów z komputera (jednorazowo, kilka sekund)...")
            } else if (syncError.isNotEmpty()) {
                setStatus(syncError + " Dotknij \"Odśwież listę\", żeby spróbować ponownie.", COLOR_RED)
            } else {
                setStatus("Brak listy produktów. Dotknij \"Odśwież listę\".", COLOR_AMBER)
            }
            return
        }
        val q = binding.searchInput.text.toString().trim()
        if (q.isEmpty() && !noCodeOnly) {
            setStatus(if (searchMode == SearchMode.ASSIGN) "Wpisz nazwę produktu." else "Wpisz nazwę, fragment nazwy albo końcówkę kodu (np. 4 ostatnie cyfry).")
            return
        }
        if (q.isNotEmpty() && TextFold.fold(q).length < 2) {
            setStatus("Wpisz co najmniej 2 znaki.", COLOR_AMBER)
            return
        }
        val hits = idx.search(q, noCodeOnly)
        lastHits = hits
        if (hits.isEmpty()) {
            setStatus(
                if (noCodeOnly) "Nie znaleziono produktu bez kodu pasującego do \"$q\". Wyłącz \"Tylko bez kodu\" albo spróbuj krótszego fragmentu."
                else "Nie znaleziono żadnego produktu. Spróbuj krótszego fragmentu nazwy.",
                COLOR_AMBER
            )
            return
        }
        appendHits(PAGE_SIZE)
        binding.searchScroll.post { binding.searchScroll.scrollTo(0, 0) }
    }

    private fun appendHits(count: Int) {
        val res = binding.searchResults
        res.findViewWithTag<View>(TAG_MORE)?.let { res.removeView(it) }
        val q = TextFold.fold(binding.searchInput.text.toString().trim())
        val numeric = q.isNotEmpty() && q.all { it.isDigit() || it == ' ' }
        val end = minOf(shownCount + count, lastHits.size)
        for (i in shownCount until end) addResultRow(lastHits[i].product, numeric)
        shownCount = end
        if (shownCount < lastHits.size) {
            val b = Button(this)
            b.isAllCaps = false
            b.tag = TAG_MORE
            b.setBackgroundResource(R.drawable.bg_btn_blue)
            b.setTextColor(COLOR_WHITE)
            b.textSize = 15f
            b.text = "Pokaż więcej (jeszcze " + (lastHits.size - shownCount) + ")"
            b.setOnClickListener { appendHits(PAGE_SIZE) }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
            lp.topMargin = dp(8)
            res.addView(b, lp)
        }
        val total = lastHits.size
        val what = if (noCodeOnly) "bez kodu: " else ""
        val action = when (searchMode) {
            SearchMode.EDIT -> "Dotknij produktu do edycji:"
            SearchMode.ASSIGN -> "Dotknij produktu, do którego ma należeć kod:"
            SearchMode.PICK -> "Dotknij produktu:"
        }
        val partial = if (shownCount < total) " Pokazuję pierwsze $shownCount, reszta pod przyciskiem." else ""
        setStatus("Znaleziono $what$total.$partial $action")
    }

    private fun addResultRow(p: Product, numeric: Boolean) {
        val stock = p.stock.replace('.', ',').ifEmpty { "0" }
        val price = p.price.replace('.', ',')
        val sub = buildString {
            append("stan: ").append(stock).append(' ').append(p.unit)
            if (price.isNotEmpty()) append("  ·  ").append(price).append(" zł")
            if (p.vat.isNotEmpty()) append("  ·  ").append(p.vat)
            if (numeric || (searchMode == SearchMode.ASSIGN && p.hasCode)) {
                if (p.hasCode) append("\nkod: ").append(p.code)
                if (p.symbol.isNotEmpty()) append(if (p.hasCode) "  ·  " else "\n").append("symbol: ").append(p.symbol)
            }
        }
        val sb = SpannableStringBuilder(p.name).append('\n').append(sub)
        if (!p.hasCode) {
            val start = sb.length + 3
            sb.append("   BEZ KODU")
            sb.setSpan(ForegroundColorSpan(COLOR_AMBER), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val b = Button(this)
        b.isAllCaps = false
        b.setBackgroundResource(R.drawable.bg_btn_neutral)
        b.setTextColor(if (searchMode == SearchMode.ASSIGN && p.hasCode) COLOR_SECONDARY else COLOR_WHITE)
        b.textSize = 16f
        b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        b.setPadding(dp(14), dp(10), dp(14), dp(10))
        b.text = sb
        b.tag = p.row
        b.setOnClickListener { onProductPicked(p) }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(6)
        binding.searchResults.addView(b, lp)
    }

    private fun onProductPicked(p: Product) {
        when (searchMode) {
            SearchMode.PICK -> pickProduct(p.row, p.name)
            SearchMode.EDIT -> editPicked(p.row, p.name)
            SearchMode.ASSIGN -> confirmAssign(p)
        }
    }

    // --- stary sposób (odbiornik sprzed wersji 3.3): szukanie robi komputer

    private fun runSearchLegacy() {
        val q = binding.searchInput.text.toString().trim()
        if (q.length < 2) {
            binding.searchStatus.text = "Wpisz co najmniej 2 znaki."
            binding.searchStatus.setTextColor(COLOR_AMBER)
            return
        }
        hideKeyboard()
        binding.searchStatus.text = "Szukam..."
        binding.searchStatus.setTextColor(COLOR_SECONDARY)
        binding.searchResults.removeAllViews()
        request("SEARCH", q, SEARCH_TIMEOUT_MS) { r -> onSearchReply(r) }
    }

    private fun onSearchReply(r: Reply) {
        if (binding.searchOverlay.visibility != View.VISIBLE) return
        if (!r.ok) {
            setConnection(CONN_FAIL)
            showSearchError(r.error)
            return
        }
        setConnection(CONN_OK)
        val f = r.f
        if (f.getOrNull(0) == "BUSY") {
            showSearchError(busyText(f.getOrNull(1)))
            return
        }
        if (f.getOrNull(0) != "OK" || f.getOrNull(1) != "LIST") {
            showSearchError(friendlyErr(f.getOrNull(1)))
            return
        }
        val total = f.getOrNull(2)?.toIntOrNull() ?: 0
        val items = f.drop(3).chunked(6).filter { it.size == 6 }
        if (total == 0 || items.isEmpty()) {
            binding.searchStatus.text = "Nie znaleziono żadnego produktu. Spróbuj krótszego fragmentu nazwy."
            binding.searchStatus.setTextColor(COLOR_AMBER)
            return
        }
        binding.searchStatus.text = if (total > items.size) {
            "Znaleziono $total. Pokazuję pierwsze ${items.size} - dopisz kolejne słowo, żeby zawęzić."
        } else {
            if (searchMode == SearchMode.EDIT) "Znaleziono: $total. Dotknij produktu do edycji:" else "Znaleziono: $total. Dotknij produktu:"
        }
        binding.searchStatus.setTextColor(COLOR_SECONDARY)
        for (item in items) {
            val row = item[0]
            val stock = item[2].replace('.', ',').ifEmpty { "0" }
            val price = item[4].replace('.', ',')
            val sub = buildString {
                append("stan: ").append(stock).append(' ').append(item[3])
                if (price.isNotEmpty()) append("  ·  ").append(price).append(" zł")
            }
            val b = Button(this)
            b.isAllCaps = false
            b.setBackgroundResource(R.drawable.bg_btn_neutral)
            b.setTextColor(COLOR_WHITE)
            b.textSize = 16f
            b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            b.setPadding(dp(14), dp(10), dp(14), dp(10))
            b.text = item[1] + "\n" + sub
            b.tag = row
            val rowNo = row.toIntOrNull() ?: 0
            b.setOnClickListener { if (searchMode == SearchMode.EDIT) editPicked(rowNo, null) else pickProduct(rowNo, null) }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dp(6)
            binding.searchResults.addView(b, lp)
        }
    }

    private fun showSearchError(text: String) {
        binding.searchStatus.text = text
        binding.searchStatus.setTextColor(COLOR_RED)
        feedback(false)
    }

    private fun setSearchEnabled(enabled: Boolean) {
        binding.searchGoBtn.isEnabled = enabled
        for (i in 0 until binding.searchResults.childCount) binding.searchResults.getChildAt(i).isEnabled = enabled
    }

    /** Odpowiedź "OK STALE": produkt na komputerze nie jest już tym, który widać na liście telefonu. */
    private fun onStale(text: String?) {
        feedback(false)
        searchNotice = text?.takeIf { it.isNotBlank() } ?: "Lista produktów na telefonie była nieaktualna. Odświeżam."
        listDirty = true
        if (!syncing) syncProducts()
        if (liveSearch()) renderLocalResults() else setStatus("")
    }

    // --- wybór produktu z listy (dodawanie / usuwanie)

    /** name = nazwa z listy telefonu; odbiornik sprawdza, czy wiersz w Excelu nadal ma tę nazwę (null = stary odbiornik). */
    private fun pickProduct(row: Int, name: String?) {
        setSearchEnabled(false)
        binding.searchStatus.text = "Wybieram produkt..."
        binding.searchStatus.setTextColor(COLOR_SECONDARY)
        request("SELECT", if (name == null) row.toString() else "$row\t$name", SELECT_TIMEOUT_MS) { r ->
            setSearchEnabled(true)
            val f = r.f
            if (r.ok && f.getOrNull(0) == "OK" && f.getOrNull(1) == "FOUND") {
                setConnection(CONN_OK)
                hideKeyboard()
                binding.searchOverlay.visibility = View.GONE
                phase = Phase.SCANNING
                showFound(f)
            } else if (!r.ok) {
                setConnection(CONN_FAIL)
                showSearchError(r.error)
            } else if (f.getOrNull(0) == "BUSY") {
                showSearchError(busyText(f.getOrNull(1)))
            } else if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "STALE") {
                setConnection(CONN_OK)
                onStale(f.getOrNull(2))
            } else {
                showSearchError(friendlyErr(f.getOrNull(1)))
            }
        }
    }

    // --- wybór produktu do edycji

    private fun editPicked(row: Int, name: String?) {
        setSearchEnabled(false)
        binding.searchStatus.text = "Pobieram dane produktu..."
        binding.searchStatus.setTextColor(COLOR_SECONDARY)
        request("GETPROD", row.toString(), SELECT_TIMEOUT_MS) { r ->
            setSearchEnabled(true)
            onProductForEdit(r, name) { msg -> showSearchError(msg) }
        }
    }

    // --- przypisanie zeskanowanego kodu do istniejącego produktu

    /** Z karty "Nie ma w bazie": szukanie produktu, do którego należy zeskanowany kod. */
    private fun startAssign() {
        if (phase != Phase.CARD || cardKind != CardKind.NEWPROD || pendingCode.isEmpty()) return
        val code = pendingCode
        hideCard()
        openSearch(SearchMode.ASSIGN, code)
    }

    private fun confirmAssign(p: Product) {
        if (p.hasCode) {
            showSearchError("Ten produkt ma już kod (${p.code}). Jeśli ma być inny, zmień go przez Edytuj produkt.")
            return
        }
        val stock = p.stock.replace('.', ',').ifEmpty { "0" }
        val price = p.price.replace('.', ',')
        val details = buildString {
            append("stan: ").append(stock).append(' ').append(p.unit)
            if (price.isNotEmpty()) append(", cena netto: ").append(price).append(" zł")
            if (p.vat.isNotEmpty()) append(", VAT ").append(p.vat)
        }
        openDialog = AlertDialog.Builder(this)
            .setTitle("Przypisać kod do tego produktu?")
            .setMessage("Kod: $assignCode\n\nProdukt:\n${p.name}\n($details)\n\nKod można później zmienić przez Edytuj produkt.")
            .setPositiveButton("PRZYPISZ") { _, _ -> doAssign(p) }
            .setNegativeButton("Anuluj", null)
            .setOnDismissListener { openDialog = null }
            .show()
    }

    private fun doAssign(p: Product) {
        val code = assignCode
        setSearchEnabled(false)
        binding.searchStatus.text = "Przypisuję kod..."
        binding.searchStatus.setTextColor(COLOR_SECONDARY)
        request("ASSIGNCODE", "${p.row}\t${p.name}\t$code", ADDPROD_TIMEOUT_MS) { r ->
            setSearchEnabled(true)
            val f = r.f
            when {
                !r.ok -> {
                    setConnection(CONN_FAIL)
                    showSearchError(r.error)
                }
                f.getOrNull(0) == "OK" && f.getOrNull(1) == "ASSIGNED" -> {
                    setConnection(CONN_OK)
                    onAssigned(code, f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Przypisano kod $code do: ${p.name}")
                }
                f.getOrNull(0) == "OK" && f.getOrNull(1) == "STALE" -> {
                    setConnection(CONN_OK)
                    onStale(f.getOrNull(2))
                }
                f.getOrNull(0) == "BUSY" -> showSearchError(busyText(f.getOrNull(1)))
                else -> showSearchError(friendlyErr(f.getOrNull(1)))
            }
        }
    }

    private fun onAssigned(code: String, text: String) {
        closeSearch()
        addRecent(text)
        feedbackDone()
        markListDirty()
        showCard("KOD PRZYPISANY", COLOR_GREEN, text, "Sprawdzam produkt po kodzie...")
        // od razu to samo, co zeskanowanie kodu: karta produktu z nazwą (do sprawdzenia, czy to na pewno ten) i ilością
        lastSentAt = 0L
        sendScan(code)
    }

    // ------------------------------------------------------------------ nowy produkt z telefonu

    private fun buildNewProductChips() {
        for (u in listOf("szt.", "op.", "kg", "l", "m")) {
            addChip(binding.npUnitRow, u) { binding.npUnit.setText(u) }
        }
        for (v in listOf(0, 5, 8, 23)) {
            val chip = addChip(binding.npVatRow, "$v%") {
                selectedVat = v
                renderVat()
            }
            chip.tag = v
            vatChips.add(chip)
        }
        renderVat()
    }

    private fun addChip(row: LinearLayout, label: String, onClick: () -> Unit): TextView {
        val t = TextView(this)
        t.text = label
        t.textSize = 15f
        t.gravity = Gravity.CENTER
        t.setTextColor(COLOR_WHITE)
        t.setBackgroundResource(R.drawable.bg_chip)
        t.isClickable = true
        t.isFocusable = true
        t.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(0, dp(44), 1f)
        lp.marginEnd = dp(6)
        row.addView(t, lp)
        return t
    }

    private fun renderVat() {
        for (c in vatChips) {
            val sel = (c.tag as? Int) == selectedVat
            c.setBackgroundResource(if (sel) R.drawable.bg_btn_green else R.drawable.bg_chip)
        }
    }

    private fun openNewProduct(code: String) {
        hideCard()
        phase = Phase.OVERLAY
        formEditRow = 0
        formOrigName = ""
        binding.npTitle.text = "Nowy produkt"
        binding.npAddBtn.text = "DODAJ DO BAZY"
        selectedVat = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("lastVat", 23)
        (binding.newProdOverlay.getChildAt(0) as? ScrollView)?.scrollTo(0, 0)
        binding.npCode.setText(code)
        binding.npName.setText("")
        binding.npQty.setText("1")
        binding.npPrice.setText("")
        binding.npUnit.setText("szt.")
        binding.npStatus.text = ""
        binding.npStatus.setTextColor(COLOR_SECONDARY)
        binding.npAddBtn.isEnabled = true
        renderVat()
        binding.newProdOverlay.visibility = View.VISIBLE
        binding.npName.requestFocus()
        showKeyboard(binding.npName)
    }

    /** Kod zeskanowany przy otwartym formularzu (nowy produkt / edycja): wpisuje się, ale tylko do pustego pola kodu. */
    private fun fillCodeFromScan(code: String) {
        if (!Regex("^[0-9A-Za-z .\\-_/]{1,64}$").matches(code)) return
        val current = binding.npCode.text.toString().trim()
        if (current.isNotEmpty()) return   // żeby przypadkowy kod w kadrze nie nadpisał wpisanego
        binding.npCode.setText(code)
        binding.npStatus.text = "Kod z aparatu: $code"
        binding.npStatus.setTextColor(COLOR_SECONDARY)
        feedback(true)
    }

    private fun closeNewProduct() {
        hideKeyboard()
        binding.newProdOverlay.visibility = View.GONE
        phase = Phase.SCANNING
    }

    private fun npError(text: String) {
        binding.npStatus.text = text
        binding.npStatus.setTextColor(COLOR_RED)
    }

    // ------------------------------------------------------------------ edycja produktu

    /** Z karty produktu (po skanowaniu / wyborze z listy): czyści oczekujący kod w Excelu i pobiera świeże dane. */
    private fun editFromCard() {
        if (phase != Phase.CARD || (cardKind != CardKind.QTY && cardKind != CardKind.EXISTS) || currentRow < 2) return
        phase = Phase.BUSY
        setCardButtonsEnabled(false)
        request("CANCEL", "", CANCEL_TIMEOUT_MS) { }
        request("GETPROD", currentRow.toString(), SELECT_TIMEOUT_MS) { r ->
            setCardButtonsEnabled(true)
            onProductForEdit(r, null) { msg ->
                // oczekujący kod został już wyczyszczony w Excelu, więc karta z ilością traci sens
                showCard("BŁĄD", COLOR_RED, "Nie można edytować produktu", msg)
                feedback(false)
                phase = Phase.SCANNING
                hideCardLater(6000)
            }
        }
    }

    /** expectedName = nazwa z listy na telefonie (null = nie sprawdzaj): gdy w Excelu wiersz jest już innym produktem, nie otwieramy edycji. */
    private fun onProductForEdit(r: Reply, expectedName: String? = null, onError: (String) -> Unit) {
        val f = r.f
        if (!r.ok) {
            setConnection(CONN_FAIL)
            onError(r.error)
        } else if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "PRODUCT") {
            setConnection(CONN_OK)
            if (expectedName != null && f.getOrNull(4) != expectedName) {
                onStale("Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.")
                return
            }
            openEditForm(f)
        } else if (f.getOrNull(0) == "BUSY") {
            onError(busyText(f.getOrNull(1)))
        } else {
            onError(friendlyErr(f.getOrNull(1)))
        }
    }

    /** f: OK, PRODUCT, wiersz, kod, nazwa, stan, j.m., cena, VAT */
    private fun openEditForm(f: List<String>) {
        hideCard()
        hideKeyboard()
        binding.searchOverlay.visibility = View.GONE
        phase = Phase.OVERLAY
        formEditRow = f.getOrNull(2)?.toIntOrNull() ?: 0
        formOrigName = f.getOrNull(4) ?: ""
        binding.npTitle.text = "Edytuj produkt"
        binding.npAddBtn.text = "ZAPISZ ZMIANY"
        (binding.newProdOverlay.getChildAt(0) as? ScrollView)?.scrollTo(0, 0)
        binding.npCode.setText(f.getOrNull(3) ?: "")
        binding.npName.setText(formOrigName)
        binding.npQty.setText((f.getOrNull(5) ?: "").replace('.', ','))
        binding.npUnit.setText(f.getOrNull(6) ?: "")
        binding.npPrice.setText((f.getOrNull(7) ?: "").replace('.', ','))
        val vat = (f.getOrNull(8) ?: "").replace("%", "").replace(',', '.').trim().toDoubleOrNull()
        selectedVat = if (vat != null && vat == Math.floor(vat) && vat.toInt() in listOf(0, 5, 8, 23)) vat.toInt() else -1
        binding.npStatus.text = if (selectedVat < 0) "Stawka VAT w Excelu jest nietypowa - wybierz właściwą." else ""
        binding.npStatus.setTextColor(if (selectedVat < 0) COLOR_AMBER else COLOR_SECONDARY)
        binding.npAddBtn.isEnabled = true
        renderVat()
        binding.newProdOverlay.visibility = View.VISIBLE
    }

    private fun addNewProduct() {
        if (phase != Phase.OVERLAY) return
        val name = binding.npName.text.toString().replace(Regex("[\\t\\r\\n]+"), " ").trim()
        val code = binding.npCode.text.toString().replace(Regex("[\\t\\r\\n]+"), " ").trim()
        val unit = binding.npUnit.text.toString().trim()
        val qtyText = binding.npQty.text.toString().trim().replace(',', '.')
        val priceText = binding.npPrice.text.toString().trim().replace(',', '.')
        if (name.isEmpty()) return npError("Wpisz nazwę produktu.")
        if (unit.isEmpty()) return npError("Wpisz jednostkę miary (np. szt.).")
        val qty = qtyText.toDoubleOrNull()
        if (qty == null || qty < 0.0) return npError("Ilość musi być liczbą (może być 0).")
        if (priceText.isEmpty()) return npError("Wpisz cenę netto (może być 0).")
        val price = priceText.toDoubleOrNull()
        if (price == null || price < 0.0) return npError("Cena musi być liczbą (np. 4,50).")
        if (selectedVat < 0) return npError("Wybierz stawkę VAT.")

        hideKeyboard()
        binding.npAddBtn.isEnabled = false
        val editing = formEditRow >= 2
        binding.npStatus.text = if (editing) "Zapisuję zmiany..." else "Dodaję do bazy..."
        binding.npStatus.setTextColor(COLOR_SECONDARY)
        val payload = if (editing) {
            listOf(formEditRow.toString(), formOrigName, code, name, qtyText, unit, selectedVat.toString(), priceText).joinToString("\t")
        } else {
            listOf(code, name, qtyText, unit, selectedVat.toString(), priceText).joinToString("\t")
        }
        request(if (editing) "EDITPROD" else "ADDPROD", payload, ADDPROD_TIMEOUT_MS) { r ->
            binding.npAddBtn.isEnabled = true
            val f = r.f
            if (r.ok && editing && f.getOrNull(0) == "OK" && f.getOrNull(1) == "EDITED") {
                setConnection(CONN_OK)
                val text = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Zapisano zmiany."
                binding.newProdOverlay.visibility = View.GONE
                phase = Phase.SCANNING
                markListDirty()
                if (text.startsWith("Bez zmian")) {
                    showCard("BEZ ZMIAN", COLOR_SECONDARY, "Nic nie zmieniono", "Dane produktu są takie same jak w Excelu.")
                } else {
                    showCard("ZAPISANO", COLOR_GREEN, text, "")
                    addRecent(text)
                    feedbackDone()
                }
                lastSentAt = System.currentTimeMillis()
                hideCardLater(4500)
            } else if (r.ok && !editing && f.getOrNull(0) == "OK" && f.getOrNull(1) == "ADDED") {
                setConnection(CONN_OK)
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("lastVat", selectedVat).apply()
                val text = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Dodano do bazy: $name"
                binding.newProdOverlay.visibility = View.GONE
                phase = Phase.SCANNING
                markListDirty()
                showCard("DODANO DO BAZY", COLOR_GREEN, text, "")
                addRecent(text)
                feedbackDone()
                lastSentAt = System.currentTimeMillis()
                hideCardLater(4500)
            } else {
                if (!r.ok) setConnection(CONN_FAIL)
                feedback(false)
                npError(
                    when {
                        !r.ok -> r.error
                        f.getOrNull(0) == "BUSY" -> busyText(f.getOrNull(1))
                        else -> friendlyErr(f.getOrNull(1))
                    }
                )
            }
        }
    }

    // ------------------------------------------------------------------ znajdowanie komputera w sieci

    private fun findComputers() {
        binding.findBtn.isEnabled = false
        binding.findList.removeAllViews()
        binding.settingsStatus.text = "Szukam komputera w sieci Wi-Fi..."
        binding.settingsStatus.setTextColor(COLOR_SECONDARY)
        discoveryExecutor.execute {
            val found = runCatching { Discovery.find(Discovery.broadcastTargets(), DISCOVERY_MS) }.getOrDefault(emptyList())
            runOnUiThread { onDiscovered(found) }
        }
    }

    private fun onDiscovered(list: List<Discovery.Found>) {
        binding.findBtn.isEnabled = true
        lastFound = list
        when (list.size) {
            0 -> {
                binding.settingsStatus.text = "Nie znalazłem komputera. Sprawdź, czy odbiornik jest uruchomiony, a telefon jest w tej samej sieci Wi-Fi " +
                    "(albo wpisz adres IP ręcznie)."
                binding.settingsStatus.setTextColor(COLOR_AMBER)
                feedback(false)
            }
            1 -> useComputer(list[0], true)
            else -> {
                binding.settingsStatus.text = "Znaleziono ${list.size} komputery. Wybierz właściwy:"
                binding.settingsStatus.setTextColor(COLOR_SECONDARY)
                for (c in list) {
                    val b = Button(this)
                    b.isAllCaps = false
                    b.setBackgroundResource(R.drawable.bg_btn_neutral)
                    b.setTextColor(COLOR_WHITE)
                    b.textSize = 15f
                    b.text = c.name + "  (" + c.ip + ")"
                    b.setOnClickListener { useComputer(c, true) }
                    val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
                    lp.topMargin = dp(6)
                    binding.findList.addView(b, lp)
                }
            }
        }
    }

    private fun useComputer(c: Discovery.Found, test: Boolean) {
        binding.ipInput.setText(c.ip)
        binding.portInput.setText(c.port.toString())
        binding.findList.removeAllViews()
        binding.settingsStatus.text = "Znaleziono komputer: ${c.name} (${c.ip})."
        binding.settingsStatus.setTextColor(COLOR_GREEN)
        if (test) saveAndTest()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showKeyboard(v: View) {
        v.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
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
        loadCacheIfNeeded()
    }

    // ------------------------------------------------------------------ zerowanie stanów przed remanentem

    private fun zeroStatus(text: String, color: Int) {
        binding.settingsStatus.text = text
        binding.settingsStatus.setTextColor(color)
    }

    private fun startZero() {
        saveSettings()
        hideKeyboard()
        binding.zeroBtn.isEnabled = false
        zeroStatus("Sprawdzam połączenie i stany na komputerze...", COLOR_SECONDARY)
        request("PING", "FULL", PING_TIMEOUT_MS) { r ->
            if (!r.ok || r.f.getOrNull(0) != "OK") {
                binding.zeroBtn.isEnabled = true
                setConnection(CONN_FAIL)
                zeroStatus(if (!r.ok) r.error else "Komputer odrzucił połączenie: ${r.f.getOrNull(1) ?: "sprawdź PIN"}.", COLOR_RED)
                return@request
            }
            setConnection(CONN_OK)
            applyPing(r)
            val proto = r.f.getOrNull(4)?.toIntOrNull() ?: 0
            val macro = r.f.getOrNull(5)?.toIntOrNull() ?: 0
            when {
                r.f.getOrNull(2) != "COM" -> {
                    binding.zeroBtn.isEnabled = true
                    zeroStatus("Odbiornik nie widzi otwartego Excela z arkuszem \"Baza\". Otwórz plik z bazą i spróbuj ponownie.", COLOR_AMBER)
                }
                proto < 6 -> {
                    binding.zeroBtn.isEnabled = true
                    zeroStatus("Zerowanie stanów wymaga odbiornika w wersji 3.3 (na komputerze działa starszy).", COLOR_AMBER)
                }
                macro < 2 -> {
                    binding.zeroBtn.isEnabled = true
                    zeroStatus("Zerowanie wymaga pliku Excela w wersji v16 lub nowszej. Otwórz Szablon_magazyn_skaner_v16, kliknij Zapisz i testuj.", COLOR_AMBER)
                }
                else -> request("ZEROINFO", "", ZERO_INFO_TIMEOUT_MS) { z -> onZeroInfo(z) }
            }
        }
    }

    private fun onZeroInfo(r: Reply) {
        binding.zeroBtn.isEnabled = true
        val f = r.f
        if (!r.ok) {
            setConnection(CONN_FAIL)
            zeroStatus(r.error, COLOR_RED)
            return
        }
        setConnection(CONN_OK)
        if (f.getOrNull(0) == "BUSY") {
            zeroStatus(busyText(f.getOrNull(1)), COLOR_RED)
            return
        }
        if (f.getOrNull(0) != "OK" || f.getOrNull(1) != "ZEROINFO") {
            zeroStatus(friendlyErr(f.getOrNull(1)), COLOR_RED)
            return
        }
        val n = f.getOrNull(2)?.toIntOrNull() ?: 0
        val value = (f.getOrNull(3) ?: "0.00").replace('.', ',')
        if (n == 0) {
            zeroStatus("Wszystkie stany są już zerowe - nie ma czego zerować.", COLOR_GREEN)
            return
        }
        zeroStatus("Czekam na potwierdzenie.", COLOR_SECONDARY)
        openDialog = AlertDialog.Builder(this)
            .setTitle("Wyzerować wszystkie stany?")
            .setMessage(
                "Pozycji ze stanem różnym od zera: $n (wartość według cen netto: $value zł).\n\n" +
                    "Najpierw komputer zapisze kopię całego pliku w folderze \"Kopie zapasowe\\Przed zerowaniem\" obok pliku z bazą. " +
                    "Dopiero potem wyzeruje kolumnę Stan. Nazwy, kody i ceny zostają. Jeśli kopia się nie zapisze, nic nie zostanie wyzerowane.\n\n" +
                    "Cofnięcie jest możliwe tylko przez otwarcie tej kopii."
            )
            .setPositiveButton("ZERUJ STANY ($n)") { _, _ -> doZero(n) }
            .setNegativeButton("Anuluj") { _, _ -> zeroStatus("Anulowano - stany bez zmian.", COLOR_SECONDARY) }
            .setCancelable(true)
            .setOnCancelListener { zeroStatus("Anulowano - stany bez zmian.", COLOR_SECONDARY) }
            .setOnDismissListener { openDialog = null }
            .show()
    }

    private fun doZero(n: Int) {
        binding.zeroBtn.isEnabled = false
        zeroStatus("Zapisuję kopię zapasową i zeruję stany (może to potrwać kilka sekund)...", COLOR_SECONDARY)
        request("ZEROALL", n.toString(), ZERO_TIMEOUT_MS) { r ->
            binding.zeroBtn.isEnabled = true
            val f = r.f
            when {
                !r.ok -> {
                    setConnection(CONN_FAIL)
                    zeroStatus(r.error + " Sprawdź na komputerze, czy stany zostały wyzerowane.", COLOR_RED)
                }
                f.getOrNull(0) == "OK" && f.getOrNull(1) == "ZEROED" -> {
                    setConnection(CONN_OK)
                    zeroStatus(f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Wyzerowano stany.", COLOR_GREEN)
                    feedbackDone()
                    markListDirty()
                }
                f.getOrNull(0) == "BUSY" -> {
                    feedback(false)
                    zeroStatus(busyText(f.getOrNull(1)) + " Nic nie zostało wyzerowane.", COLOR_RED)
                }
                else -> {
                    feedback(false)
                    zeroStatus(friendlyErr(f.getOrNull(1)), COLOR_RED)
                }
            }
        }
    }

    private fun saveAndTest() {
        saveSettings()
        hideKeyboard()
        binding.settingsStatus.text = "Łączę z komputerem..."
        binding.settingsStatus.setTextColor(COLOR_SECONDARY)
        request("PING", "FULL", PING_TIMEOUT_MS) { r ->
            if (!r.ok) {
                setConnection(CONN_FAIL)
                binding.settingsStatus.text = r.error
                binding.settingsStatus.setTextColor(COLOR_RED)
                feedback(false)
            } else if (r.f.getOrNull(0) == "OK") {
                setConnection(CONN_OK)
                applyPing(r)
                val com = r.f.getOrNull(2) == "COM"
                val macroVer = r.f.getOrNull(5)?.toIntOrNull() ?: 0
                val oldReceiver = receiverProto in 0..2
                val midReceiver = receiverProto in 3..4   // odbiornik 3.0/3.1: bez trybu Nowy produkt
                val prevReceiver = receiverProto == 5     // odbiornik 3.2: bez szukania na telefonie, przypisywania kodów i zerowania
                val text = StringBuilder()
                if (com) {
                    text.append("Połączono. Odbiornik widzi Excela z bazą, więc karta produktu będzie działać.")
                    if (oldReceiver) {
                        text.append(" Uwaga: na komputerze działa stara wersja odbiornika - zainstaluj wersję 3, żeby korzystać ze wszystkich funkcji.")
                    } else if (midReceiver) {
                        text.append(" Uwaga: na komputerze działa starsza wersja odbiornika - zainstaluj wersję 3.2, żeby korzystać z trybu Nowy produkt.")
                    } else if (prevReceiver) {
                        text.append(" Uwaga: na komputerze działa odbiornik 3.2 - zainstaluj 3.3, żeby szukać na żywo, przypisywać kody i zerować stany.")
                    } else if (macroVer < 1) {
                        text.append(" Cofanie z telefonu wymaga makr z pliku Szablon_magazyn_skaner_v15 lub nowszego (opis w instrukcji).")
                    } else if (macroVer < 2) {
                        text.append(" Zerowanie stanów z telefonu wymaga pliku Szablon_magazyn_skaner_v16 lub nowszego.")
                    }
                } else {
                    text.append("Połączono, ale odbiornik nie widzi otwartego Excela z arkuszem \"Baza\". Kody będą wpisywane, bez karty produktu. Otwórz plik w Excelu na komputerze i kliknij Zapisz i testuj ponownie.")
                }
                binding.settingsStatus.text = text.toString()
                val warn = !com || oldReceiver || midReceiver || prevReceiver || macroVer < 1
                binding.settingsStatus.setTextColor(if (warn) COLOR_AMBER else COLOR_GREEN)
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
        discoveryExecutor.shutdown()
        runCatching { scanner.close() }
        runCatching { tone?.release() }
    }

    companion object {
        /** Okresowe sprawdzanie połączenia (PING). Testy automatyczne wyłączają je, żeby liczyć żądania. */
        @Volatile
        var pollingEnabled = true

        private val FRACTIONAL_UNITS = setOf("kg", "g", "l", "m", "mb")
        private const val PREFS = "cfg"
        private const val DEFAULT_PORT = 5599
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val PING_TIMEOUT_MS = 6000
        private const val POLL_MS = 5000L
        private const val POLL_TIMEOUT_MS = 3500
        private const val MODE_TIMEOUT_MS = 8000
        private const val SEARCH_TIMEOUT_MS = 15000
        private const val LISTALL_TIMEOUT_MS = 20000
        private const val ZERO_INFO_TIMEOUT_MS = 15000
        private const val ZERO_TIMEOUT_MS = 60000
        private const val SAVE_TIMEOUT_MS = 30000
        private const val PAGE_SIZE = 40
        private const val SEARCH_DEBOUNCE_MS = 120L
        // po własnych operacjach stan produktu poprawia się lokalnie, a zmiany struktury (nowy produkt, edycja, kod, zerowanie, cofnięcie)
        // odświeżają listę od razu - lista starsza niż to jest pobierana ponownie dopiero przy otwarciu szukania (ręczne zmiany w Excelu)
        private const val SYNC_MIN_AGE_MS = 120000L
        private const val SYNC_RETRY_MS = 30000L
        private const val MAX_LIST_CHUNKS = 20
        private const val TAG_MORE = "more"
        private const val SELECT_TIMEOUT_MS = 10000
        private const val ADDPROD_TIMEOUT_MS = 30000
        private const val UNDO_TIMEOUT_MS = 15000
        private const val DISCOVERY_MS = 2600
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
