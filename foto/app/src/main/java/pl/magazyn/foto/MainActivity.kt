package pl.magazyn.foto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Skaner Foto: rozpoznawanie produktu po zdjęciu opakowania.
 *
 * Aparat czyta napisy z opakowania, aplikacja proponuje pasujące produkty z Bazy, a po wybraniu można dodać ilość
 * albo edytować produkt (te same polecenia i te same zabezpieczenia co w Skanerze 4: wiersz w Excelu musi mieć tę samą nazwę,
 * zapis ilości nigdy nie jest ponawiany na ślepo). Aplikacja jest osobna: ma własne ustawienia i własną listę produktów.
 */
class MainActivity : AppCompatActivity() {

    private enum class Phase { LIVE, PANEL }

    // ------------------------------------------------------------------ widoki

    private lateinit var root: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var statusView: TextView
    private lateinit var hintView: TextView
    private lateinit var freezeBtn: Button
    private lateinit var torchBtn: Button
    private lateinit var searchInput: EditText
    private lateinit var resultsBox: LinearLayout
    private lateinit var resultsScroll: ScrollView
    private lateinit var overlay: FrameLayout
    private lateinit var panelBox: LinearLayout

    // ------------------------------------------------------------------ stan

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val matchExecutor = Executors.newSingleThreadExecutor()
    private val discoveryExecutor = Executors.newSingleThreadExecutor()
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var client: ReceiverClient

    private var phase = Phase.LIVE
    private var frozen = false
    private var torchOn = false
    private var touching = false
    private var touchGen = 0
    private var lastSignature = ""
    private var listVersion = 0
    private var camera: Camera? = null
    private var analyzer: OcrAnalyzer? = null
    private val evidence = EvidenceWindow(5)
    private var matchSeq = 0

    private var products: List<Product> = emptyList()
    private var index: ProductIndex? = null
    private var matcher: PhotoMatcher? = null
    private var listSource = ""          // "pc" (z komputera), "csv" (z pliku) albo "" (brak)
    private var listAt = 0L
    private var listInfo = ""

    private var connOk = false
    private var receiverProto = -1
    private var excelSheet = ""
    private var pollInFlight = false
    private var syncing = false
    private var syncGen = 0
    private var syncError = ""

    /** Komputer czeka w Excelu na ilość po poleceniu SELECT (trzeba go zwolnić poleceniem CANCEL, gdy ilość nie zostanie wysłana). */
    private var pendingSelect = false

    private var panelStatus: TextView? = null
    private var panelButtons: List<Button> = emptyList()

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else hintView.text = "Brak zgody na aparat. Szukanie ręczne nadal działa (pole poniżej)."
    }

    private val pickCsv = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCsvFrom(uri)
    }

    // ------------------------------------------------------------------ start

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        client = ReceiverClient(
            config = { ReceiverClient.Config(prefs.getString("host", "").orEmpty().trim(), prefs.getInt("port", DEFAULT_PORT), prefs.getString("pin", "").orEmpty().trim()) },
            post = { r -> handler.post(r) }
        )
        buildUi()
        loadSavedList()
        renderStatus()
        renderResults(emptyList(), null)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (phase == Phase.PANEL) closePanelCancelling() else finish()
            }
        })
        if (!cameraEnabled) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else requestCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        handler.post(pollRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(pollRunnable)
        // Komputer czeka w Excelu na ilość: zwolnij go, żeby nie blokował Skanera 4 i Excela.
        if (pendingSelect) {
            sendCancel()
            if (phase == Phase.PANEL) closePanel()
        }
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        analyzer?.close()
        client.shutdown()
        ioExecutor.shutdown()
        matchExecutor.shutdown()
        discoveryExecutor.shutdown()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollOnce()
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** Dopóki palec dotyka ekranu (i chwilę po), lista propozycji się nie przebudowuje, żeby nie uciekła spod palca. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchGen++
                touching = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val g = ++touchGen
                handler.postDelayed({ if (g == touchGen) touching = false }, 700)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // ------------------------------------------------------------------ pomocnicze widoki

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int = 14, strokeColor: Int = 0): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor)
        return d
    }

    private fun tv(text: String, sp: Float = 15f, color: Int = C_TEXT, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sp
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun btn(label: String, color: Int, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setTextColor(C_TEXT)
        b.setTypeface(b.typeface, Typeface.BOLD)
        b.textSize = 16f
        b.background = rounded(color, 16)
        b.minHeight = dp(52)
        b.minimumHeight = dp(52)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun lp(w: Int, h: Int, weight: Float = 0f, top: Int = 0, bottom: Int = 0, left: Int = 0, right: Int = 0): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(w, h, weight)
        p.setMargins(dp(left), dp(top), dp(right), dp(bottom))
        return p
    }

    private fun edit(hint: String, inputType: Int, text: String = ""): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(text)
        e.inputType = inputType
        e.setTextColor(C_TEXT)
        e.setHintTextColor(C_HINT)
        e.textSize = 16f
        e.setSingleLine(true)
        e.background = rounded(C_INPUT, 12, 0x2EFFFFFF)
        e.setPadding(dp(12), dp(10), dp(12), dp(10))
        return e
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun nowText(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    // ------------------------------------------------------------------ budowa ekranu

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(C_BG)

        val main = LinearLayout(this)
        main.orientation = LinearLayout.VERTICAL

        // pasek górny
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.setPadding(dp(14), dp(10), dp(10), dp(6))
        val title = tv("Skaner Foto", 18f, C_TEXT, true)
        top.addView(title, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        statusView = tv("", 12f, C_SECONDARY)
        statusView.gravity = Gravity.END
        top.addView(statusView, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, left = 10, right = 8))
        val settingsBtn = btn("Ustawienia", C_NEUTRAL) { openSettings() }
        settingsBtn.textSize = 13f
        settingsBtn.minHeight = dp(40)
        settingsBtn.minimumHeight = dp(40)
        settingsBtn.contentDescription = "ustawienia"
        top.addView(settingsBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        main.addView(top, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // podgląd z aparatu
        val camFrame = FrameLayout(this)
        previewView = PreviewView(this)
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        camFrame.addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        hintView = tv("Skieruj aparat na przód opakowania (napisy muszą być ostre i dobrze oświetlone).", 13f, C_TEXT)
        hintView.setPadding(dp(10), dp(6), dp(10), dp(6))
        hintView.background = rounded(0xB3101820.toInt(), 10)
        val hintLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        hintLp.setMargins(dp(10), dp(10), dp(10), dp(10))
        camFrame.addView(hintView, hintLp)
        val camButtons = LinearLayout(this)
        camButtons.orientation = LinearLayout.VERTICAL
        freezeBtn = btn("Zatrzymaj", 0xCC2B3643.toInt()) { toggleFreeze() }
        freezeBtn.textSize = 13f
        freezeBtn.minHeight = dp(40)
        freezeBtn.minimumHeight = dp(40)
        freezeBtn.contentDescription = "zatrzymaj"
        torchBtn = btn("Latarka", 0xCC2B3643.toInt()) { toggleTorch() }
        torchBtn.textSize = 13f
        torchBtn.minHeight = dp(40)
        torchBtn.minimumHeight = dp(40)
        torchBtn.contentDescription = "latarka"
        camButtons.addView(freezeBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40), bottom = 6))
        camButtons.addView(torchBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        val cbLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
        cbLp.setMargins(dp(8), dp(8), dp(8), dp(8))
        camFrame.addView(camButtons, cbLp)
        main.addView(camFrame, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 4f))

        // ręczne szukanie
        searchInput = edit("Szukaj ręcznie: nazwa, kod albo końcówka kodu", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        searchInput.contentDescription = "szukaj"
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshResults()
            }
        })
        main.addView(searchInput, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8, bottom = 6, left = 12, right = 12))

        // propozycje
        resultsScroll = ScrollView(this)
        resultsBox = LinearLayout(this)
        resultsBox.orientation = LinearLayout.VERTICAL
        resultsBox.setPadding(dp(12), dp(2), dp(12), dp(12))
        resultsScroll.addView(resultsBox, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        main.addView(resultsScroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 6f))

        root.addView(main, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // nakładka na karty i formularze
        overlay = FrameLayout(this)
        overlay.setBackgroundColor(0xFF0B0F14.toInt())
        overlay.visibility = View.GONE
        overlay.isClickable = true
        val sv = ScrollView(this)
        sv.isFillViewport = true
        panelBox = LinearLayout(this)
        panelBox.orientation = LinearLayout.VERTICAL
        panelBox.setPadding(dp(18), dp(22), dp(18), dp(22))
        sv.addView(panelBox, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
        renderStatus()
    }

    // ------------------------------------------------------------------ aparat i odczyt napisów

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            val a = OcrAnalyzer(onFrame = { lines -> onOcrLines(lines) })
            a.enabled = phase == Phase.LIVE && !frozen
            analyzer?.close()
            analyzer = a
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1080, 1920))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor, a)
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                torchBtn.visibility = if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.GONE
            } catch (e: Exception) {
                hintView.text = "Nie udało się uruchomić aparatu: " + (e.message ?: "")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateAnalyzer() {
        analyzer?.enabled = phase == Phase.LIVE && !frozen
    }

    private fun toggleFreeze() {
        frozen = !frozen
        freezeBtn.text = if (frozen) "Wznów" else "Zatrzymaj"
        if (!frozen) evidence.clear()
        hintView.text = if (frozen) "Podgląd zatrzymany: propozycje się nie zmieniają. Dotknij „Wznów”, żeby czytać dalej." else HINT_LIVE
        updateAnalyzer()
    }

    private fun toggleTorch() {
        torchOn = !torchOn
        camera?.cameraControl?.enableTorch(torchOn)
        torchBtn.text = if (torchOn) "Latarka: wł." else "Latarka"
    }

    /** Wołane na wątku głównym z każdej przeczytanej klatki (i z testów). */
    internal fun onOcrLines(lines: List<OcrLine>) {
        if (phase != Phase.LIVE || frozen) return
        evidence.add(OcrText.evidence(lines))
        refreshResults()
    }

    /** Odświeża listę propozycji: ręczne szukanie, jeśli coś wpisano, a w przeciwnym razie dopasowanie do napisów z aparatu. */
    private fun refreshResults() {
        val q = searchInput.text.toString().trim()
        if (q.isNotEmpty()) {
            val idx = index
            if (idx == null) {
                renderResults(emptyList(), null)
                return
            }
            val hits = idx.search(q).take(MAX_MANUAL)
            renderResults(hits.map { PhotoMatch(it.product, 0.0) }, "ręczne")
            return
        }
        if (phase != Phase.LIVE || touching) return
        val m = matcher
        if (m == null) {
            renderResults(emptyList(), null)
            return
        }
        val ev = evidence.combined()
        val seq = ++matchSeq
        matchExecutor.execute {
            val res = if (ev.words.isEmpty()) emptyList() else m.suggest(ev, MAX_PHOTO)
            runOnUiThread {
                if (seq == matchSeq && phase == Phase.LIVE && !touching && searchInput.text.isNullOrBlank()) {
                    renderResults(res, if (ev.words.isEmpty()) null else "foto")
                }
            }
        }
    }

    private fun renderResults(list: List<PhotoMatch>, kind: String?) {
        val sig = (kind ?: "-") + "|" + products.size + "|" + listVersion + "|" + searchInput.text.isNullOrBlank() + "|" + list.joinToString(",") { it.product.row.toString() + ":" + it.level + ":" + it.product.stock }
        if (sig == lastSignature && resultsBox.childCount > 0) return
        lastSignature = sig
        resultsBox.removeAllViews()
        if (list.isEmpty()) {
            val msg = when {
                products.isEmpty() -> "Brak listy produktów. Otwórz Ustawienia i pobierz listę z komputera albo zaimportuj plik CSV z Excela."
                !searchInput.text.isNullOrBlank() -> "Nic nie znalazłem. Spróbuj innego słowa albo końcówki kodu."
                else -> "Czekam na napisy z opakowania… Propozycje pojawią się tutaj."
            }
            val t = tv(msg, 14f, C_SECONDARY)
            t.setPadding(dp(4), dp(14), dp(4), dp(4))
            resultsBox.addView(t)
            return
        }
        for (m in list) resultsBox.addView(resultRow(m, kind == "foto"))
    }

    private fun infoOf(p: Product): String {
        val sb = StringBuilder()
        sb.append("Stan: ").append(p.stock.replace('.', ',')).append(' ').append(p.unit)
        if (p.price.isNotBlank()) sb.append("  ·  cena netto ").append(p.price.replace('.', ','))
        if (p.vat.isNotBlank()) sb.append("  ·  VAT ").append(p.vat.replace("%", "")).append('%')
        return sb.toString()
    }

    private fun resultRow(m: PhotoMatch, showLevel: Boolean): View {
        val p = m.product
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.background = rounded(C_CARD, 14, 0x1FFFFFFF)
        row.setPadding(dp(14), dp(10), dp(12), dp(10))
        row.contentDescription = "wynik " + p.name
        row.tag = p.row
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(tv(p.name, 16f, C_TEXT, true))
        col.addView(tv(infoOf(p), 12f, C_SECONDARY))
        val codes = (listOf(p.code) + p.codes).filter { it.isNotBlank() }
        col.addView(tv(if (codes.isEmpty()) "bez kodu kreskowego" else "kod: " + codes.joinToString(", "), 11f, if (codes.isEmpty()) C_AMBER else C_HINT))
        row.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (showLevel) {
            val dots = when (m.level) { 3 -> "●●●"; 2 -> "●●○"; else -> "●○○" }
            val color = when (m.level) { 3 -> C_GREEN; 2 -> C_AMBER; else -> C_HINT }
            row.addView(tv(dots, 14f, color), lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, left = 8))
        }
        row.setOnClickListener { openSheet(p) }
        val rl = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 6)
        row.layoutParams = rl
        return row
    }

    // ------------------------------------------------------------------ nakładka (karty i formularze)

    private fun showPanel(build: (LinearLayout) -> Unit) {
        hideKeyboard()
        panelBox.removeAllViews()
        panelStatus = null
        panelButtons = emptyList()
        build(panelBox)
        overlay.visibility = View.VISIBLE
        phase = Phase.PANEL
        updateAnalyzer()
    }

    private fun closePanel() {
        hideKeyboard()
        overlay.visibility = View.GONE
        panelBox.removeAllViews()
        panelStatus = null
        panelButtons = emptyList()
        phase = Phase.LIVE
        settingsMsg = null
        evidence.clear()
        updateAnalyzer()
        refreshResults()
    }

    /** Zamknięcie panelu przyciskiem Wstecz / Anuluj: gdy komputer czeka na ilość, zwalniamy go. */
    private fun closePanelCancelling() {
        if (pendingSelect) sendCancel()
        closePanel()
    }

    private fun sendCancel() {
        pendingSelect = false
        client.request("CANCEL", "", CANCEL_TIMEOUT_MS) { }
    }

    private fun setPanelBusy(text: String, color: Int = C_SECONDARY) {
        panelStatus?.text = text
        panelStatus?.setTextColor(color)
        for (b in panelButtons) b.isEnabled = false
    }

    private fun setPanelIdle(text: String, color: Int) {
        panelStatus?.text = text
        panelStatus?.setTextColor(color)
        for (b in panelButtons) b.isEnabled = true
    }

    /** Prosty panel z tytułem, treścią i przyciskami. */
    private fun messagePanel(title: String, color: Int, body: String, vararg actions: Pair<String, () -> Unit>) {
        showPanel { box ->
            box.addView(tv(title, 22f, color, true))
            val t = tv(body, 16f, C_TEXT)
            t.setPadding(0, dp(12), 0, dp(16))
            box.addView(t)
            val btns = ArrayList<Button>()
            for ((i, a) in actions.withIndex()) {
                val b = btn(a.first, if (i == 0) C_BLUE else C_NEUTRAL, a.second)
                b.contentDescription = a.first
                btns.add(b)
                box.addView(b, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            }
            panelButtons = btns
        }
    }

    private fun toast(title: String, color: Int, body: String, afterMs: Long = 2500L) {
        messagePanel(title, color, body, "OK" to { closePanel() })
        handler.postDelayed({ if (phase == Phase.PANEL && panelBox.childCount > 0 && (panelBox.getChildAt(0) as? TextView)?.text?.toString() == title) closePanel() }, afterMs)
    }

    // ------------------------------------------------------------------ karta produktu

    private fun openSheet(p: Product) {
        showPanel { box ->
            box.addView(tv(p.name, 22f, C_TEXT, true))
            val info = tv(infoOf(p), 15f, C_SECONDARY)
            info.setPadding(0, dp(8), 0, 0)
            box.addView(info)
            val codes = (listOf(p.code) + p.codes).filter { it.isNotBlank() }
            box.addView(tv(if (codes.isEmpty()) "Bez kodu kreskowego" else "Kody: " + codes.joinToString(", "), 13f, if (codes.isEmpty()) C_AMBER else C_HINT))
            if (p.symbol.isNotBlank()) box.addView(tv("Symbol dostawcy: " + p.symbol, 13f, C_HINT))
            val note = tv("Stan pochodzi z listy (${listInfoShort()}). Przy dodawaniu ilości aplikacja pokaże aktualny stan z Excela.", 12f, C_HINT)
            note.setPadding(0, dp(6), 0, dp(14))
            box.addView(note)
            val status = tv("", 14f, C_SECONDARY)
            status.setPadding(0, 0, 0, dp(6))
            box.addView(status)
            panelStatus = status
            val add = btn("DODAJ ILOŚĆ", C_GREEN) { startAdd(p) }
            add.contentDescription = "dodaj ilość"
            val editB = btn("EDYTUJ PRODUKT", C_BLUE) { startEdit(p) }
            editB.contentDescription = "edytuj produkt"
            val close = btn("ZAMKNIJ", C_NEUTRAL) { closePanelCancelling() }
            close.contentDescription = "zamknij"
            panelButtons = listOf(add, editB, close)
            box.addView(add, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 6))
            box.addView(editB, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            box.addView(close, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
        }
    }

    private fun listInfoShort(): String = if (listAt == 0L) "brak daty" else (if (listSource == "csv") "plik CSV, " else "komputer, ") + SimpleDateFormat("d.MM HH:mm", Locale.getDefault()).format(Date(listAt))

    /** Sprawdza, czy z komputerem można pracować (jest odbiornik w wersji 3.3+ i odpowiada). Zwraca tekst błędu albo null. */
    private fun connectionProblem(): String? {
        if (prefs.getString("host", "").orEmpty().isBlank()) return "Wpisz adres komputera w Ustawieniach."
        if (!connOk) return "Brak połączenia z komputerem. Sprawdź Wi-Fi i czy odbiornik działa (Ustawienia)."
        if (receiverProto in 0..5) return "Odbiornik na komputerze jest w starej wersji. Zainstaluj odbiornik 3.3 lub nowszy."
        return null
    }

    // ------------------------------------------------------------------ dodawanie ilości

    private class QtyOp(val row: Int, val name: String, val unit: String, val stockBefore: String, val qty: String)

    private fun startAdd(p: Product) {
        val problem = connectionProblem()
        if (problem != null) {
            setPanelIdle(problem, C_AMBER)
            return
        }
        setPanelBusy("Wybieram produkt w Excelu…")
        // CANCEL najpierw: po nieudanej próbie komputer mógł jeszcze czekać na ilość (kolejność poleceń jest zachowana)
        if (pendingSelect) sendCancel()
        client.request("SELECT", Replies.selectPayload(p.row, p.name), SELECT_TIMEOUT_MS) { r ->
            when (val x = Replies.select(r)) {
                is Replies.SelectResult.Found -> onSelected(p, x)
                is Replies.SelectResult.Busy -> setPanelIdle(x.text, C_AMBER)
                is Replies.SelectResult.Stale -> onStale(x.text)
                is Replies.SelectResult.Failed -> {
                    if (!r.ok) connOk = false
                    setPanelIdle(x.text, C_RED)
                }
            }
        }
    }

    private fun onSelected(p: Product, f: Replies.SelectResult.Found) {
        connOk = true
        if (f.mode != "ADD") {
            // Dla innych arkuszy komputer nie czeka na ilość, ale dla pewności zwalniamy go.
            sendCancel()
            val what = when (f.mode) {
                "REMOVE" -> "Excel jest teraz w arkuszu USUWANIE (odejmowanie ilości). Ta aplikacja tylko dodaje ilość, żeby nic nie odjąć przez pomyłkę. Przełącz Excel na arkusz Skanowanie i spróbuj ponownie."
                "NEWPROD" -> "Excel jest teraz w arkuszu Nowy produkt. Przełącz go na arkusz Skanowanie i spróbuj ponownie."
                else -> "Na komputerze aktywny jest inny arkusz niż Skanowanie. Przełącz Excel na arkusz Skanowanie i spróbuj ponownie."
            }
            setPanelIdle(what, C_AMBER)
            return
        }
        pendingSelect = true
        showQtyPanel(p, f)
    }

    private fun showQtyPanel(p: Product, f: Replies.SelectResult.Found) {
        showPanel { box ->
            box.addView(tv("DODAWANIE", 14f, C_GREEN, true))
            val name = tv(f.name, 22f, C_TEXT, true)
            name.setPadding(0, dp(4), 0, 0)
            box.addView(name)
            box.addView(tv("Stan w Excelu teraz: " + f.stock.replace('.', ',') + " " + f.unit, 15f, C_SECONDARY))
            val qty = edit("Ile dodać", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL, "1")
            qty.textSize = 28f
            qty.gravity = Gravity.CENTER
            qty.contentDescription = "ilość"
            box.addView(qty, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 14))
            val chips = LinearLayout(this)
            chips.orientation = LinearLayout.HORIZONTAL
            for (c in Quantities.chips(f.unit)) {
                val b = btn(c, C_NEUTRAL) { qty.setText(c); qty.setSelection(qty.text.length) }
                b.textSize = 14f
                b.minHeight = dp(44)
                b.minimumHeight = dp(44)
                b.minWidth = 0
                b.minimumWidth = 0
                b.setPadding(dp(4), 0, dp(4), 0)
                b.contentDescription = "ilość " + c
                chips.addView(b, lp(0, dp(44), 1f, left = 2, right = 2))
            }
            box.addView(chips, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            val status = tv("", 14f, C_SECONDARY)
            status.setPadding(0, dp(10), 0, dp(4))
            box.addView(status)
            panelStatus = status
            val ok = btn("DODAJ", C_GREEN) {
                val raw = qty.text.toString().trim().replace(',', '.')
                val err = Quantities.validate(raw, f.unit)
                if (err != null) {
                    setPanelIdle(err, C_AMBER)
                } else {
                    sendQty(QtyOp(f.row, f.name, f.unit, f.stock, raw))
                }
            }
            ok.contentDescription = "dodaj"
            val cancel = btn("ANULUJ", C_NEUTRAL) { closePanelCancelling() }
            cancel.contentDescription = "anuluj"
            panelButtons = listOf(ok, cancel)
            box.addView(ok, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 6))
            box.addView(cancel, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
        }
    }

    private fun sendQty(op: QtyOp) {
        setPanelBusy("Zapisuję w Excelu…")
        client.request(
            "QTY", op.qty, qtyTimeoutMs, busyRetries = QTY_BUSY_RETRIES, busyDelayMs = QTY_BUSY_DELAY_MS,
            onRetry = { n -> panelStatus?.text = "Excel zajęty, ponawiam ($n/$QTY_BUSY_RETRIES)…" }
        ) { r -> onQtyReply(op, r) }
    }

    private fun onQtyReply(op: QtyOp, r: Reply) {
        when (QtyReply.classify(r)) {
            QtyOutcome.DONE -> {
                connOk = true
                pendingSelect = false
                val text = r.f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Zapisano w Excelu."
                StockText.after(text)?.let { setLocalStock(op.row, it) }
                toast("DODANO", C_GREEN, text)
            }
            QtyOutcome.BUSY -> {
                connOk = r.ok
                messagePanel(
                    "NIE ZAPISANO", C_RED,
                    "Excel jest zajęty (okno dialogowe albo edycja komórki). Zamknij je na komputerze i spróbuj ponownie. Nic nie zostało zapisane.",
                    "SPRÓBUJ OD NOWA" to { retryFrom(op) }, "ZAMKNIJ" to { closePanelCancelling() }
                )
            }
            QtyOutcome.REJECTED -> {
                connOk = r.ok
                messagePanel(
                    "NIE ZAPISANO", C_RED,
                    ProtocolText.friendlyErr(r.sub) + " Nic nie zostało zapisane.",
                    "SPRÓBUJ OD NOWA" to { retryFrom(op) }, "ZAMKNIJ" to { closePanelCancelling() }
                )
            }
            QtyOutcome.UNSURE -> {
                if (!r.ok) connOk = false
                // Nigdy nie powtarzamy zapisu na ślepo (ilość mogła już trafić do Excela): najpierw sprawdzamy stan.
                messagePanel(
                    "NIE WIEM, CZY ZAPISANO", C_AMBER,
                    (if (!r.ok) r.error else ProtocolText.friendlyErr(r.sub)) + "\nOperacja: dodanie " + op.qty.replace('.', ',') + " " + op.unit + " do: " + op.name + ".",
                    "SPRAWDŹ STAN W EXCELU" to { checkStock(op) }, "ZAMKNIJ" to { closePanelCancelling() }
                )
            }
        }
    }

    private fun retryFrom(op: QtyOp) {
        val p = products.firstOrNull { it.row == op.row && CodeLookup.sameName(it.name, op.name) }
        if (p == null) {
            closePanelCancelling()
            return
        }
        pendingSelect = true      // wymusza CANCEL przed nowym SELECT
        openSheet(p)
        startAdd(p)
    }

    /** Po niepewnym wyniku: czyta stan produktu prosto z Excela i porównuje ze stanem sprzed operacji. */
    private fun checkStock(op: QtyOp) {
        setPanelBusy("Sprawdzam aktualny stan w Excelu…")
        client.request("GETPROD", op.row.toString(), SELECT_TIMEOUT_MS) { r ->
            val x = Replies.getProd(r)
            if (x !is Replies.ProductResult.Ok || !CodeLookup.sameName(x.data.name, op.name)) {
                val why = when (x) {
                    is Replies.ProductResult.Busy -> x.text
                    is Replies.ProductResult.Failed -> x.text
                    is Replies.ProductResult.Ok -> "w tym wierszu Excela jest teraz inny produkt"
                }
                messagePanel(
                    "NIE UDAŁO SIĘ SPRAWDZIĆ", C_AMBER,
                    "Nie mogę sprawdzić stanu ($why). Sprawdź Historię w Excelu na komputerze. Nie ponawiam zapisu, żeby nie dodać ilości dwa razy.",
                    "SPRAWDŹ JESZCZE RAZ" to { checkStock(op) }, "ZAMKNIJ" to { closePanelCancelling() }
                )
                return@request
            }
            val shown = x.data.stock.replace('.', ',')
            when (StockCheck.verdict(op.stockBefore, op.qty, false, x.data.stock)) {
                StockCheck.Verdict.APPLIED -> {
                    pendingSelect = false
                    setLocalStock(op.row, x.data.stock)
                    toast("ZAPISANO", C_GREEN, "Po sprawdzeniu: ilość trafiła do Excela. Stan teraz: $shown ${op.unit}", 4000L)
                }
                StockCheck.Verdict.NOT_APPLIED -> messagePanel(
                    "NIE ZAPISANO", C_RED,
                    "Sprawdziłem w Excelu: ilość NIE została zapisana (stan nadal: $shown ${op.unit}). Możesz spróbować od nowa.",
                    "SPRÓBUJ OD NOWA" to { retryFrom(op) }, "ZAMKNIJ" to { closePanelCancelling() }
                )
                StockCheck.Verdict.DIFFERENT -> messagePanel(
                    "STAN INNY NIŻ OCZEKIWANY", C_AMBER,
                    "Stan w Excelu to $shown ${op.unit}, a po tej operacji powinno być " +
                        Quantities.format((StockCheck.parse(op.stockBefore) ?: 0.0) + (StockCheck.parse(op.qty) ?: 0.0)) +
                        ". Nie ponawiam, żeby nie zepsuć stanu. Sprawdź Historię w Excelu i w razie potrzeby popraw ręcznie (Edytuj produkt).",
                    "ZAMKNIJ" to { closePanelCancelling() }
                )
                StockCheck.Verdict.UNKNOWN -> messagePanel(
                    "NIE MOGĘ PORÓWNAĆ STANÓW", C_AMBER,
                    "Przed: ${op.stockBefore}, teraz: $shown. Sprawdź Historię w Excelu.",
                    "ZAMKNIJ" to { closePanelCancelling() }
                )
            }
        }
    }

    private fun onStale(text: String) {
        pendingSelect = false
        messagePanel(
            "LISTA NIEAKTUALNA", C_AMBER,
            "$text\nLista produktów na telefonie nie zgadza się z Excelem (np. ktoś zmienił Bazę albo plik CSV jest stary). Odświeżam listę z komputera; potem wybierz produkt jeszcze raz.",
            "OK" to { closePanel() }
        )
        if (receiverProto >= 6 && connOk) syncProducts()
    }

    // ------------------------------------------------------------------ edycja produktu

    private fun startEdit(p: Product) {
        val problem = connectionProblem()
        if (problem != null) {
            setPanelIdle(problem, C_AMBER)
            return
        }
        setPanelBusy("Pobieram dane produktu z Excela…")
        client.request("GETPROD", p.row.toString(), SELECT_TIMEOUT_MS) { r ->
            when (val x = Replies.getProd(r)) {
                is Replies.ProductResult.Ok -> {
                    connOk = true
                    if (!CodeLookup.sameName(x.data.name, p.name)) onStale("Produkt w bazie zmienił się w międzyczasie.")
                    else showEditForm(x.data)
                }
                is Replies.ProductResult.Busy -> setPanelIdle(x.text, C_AMBER)
                is Replies.ProductResult.Failed -> {
                    if (!r.ok) connOk = false
                    setPanelIdle(x.text, C_RED)
                }
            }
        }
    }

    private fun showEditForm(d: Replies.ProductData) {
        var vat = Replies.vatOf(d.vat) ?: -1
        showPanel { box ->
            box.addView(tv("EDYTUJ PRODUKT", 14f, C_BLUE, true))
            fun field(label: String, value: String, type: Int, desc: String): EditText {
                val l = tv(label, 12f, C_SECONDARY)
                l.setPadding(dp(2), dp(10), 0, dp(2))
                box.addView(l)
                val e = edit(label, type, value)
                e.contentDescription = desc
                box.addView(e, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                return e
            }
            val txt = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            val num = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            val name = field("Nazwa produktu", d.name, txt, "nazwa")
            val code = field("Kod kreskowy (kolumna C)", d.code, txt, "kod")
            val qty = field("Ilość (stan)", d.stock.replace('.', ','), num, "stan")
            val unit = field("Jednostka", d.unit, txt, "jednostka")
            val price = field("Cena netto", d.price.replace('.', ','), num, "cena")
            val vl = tv("Stawka VAT", 12f, C_SECONDARY)
            vl.setPadding(dp(2), dp(10), 0, dp(2))
            box.addView(vl)
            val vatRow = LinearLayout(this)
            vatRow.orientation = LinearLayout.HORIZONTAL
            val vatButtons = ArrayList<Button>()
            fun paintVat() {
                for ((i, rate) in Replies.VAT_RATES.withIndex()) vatButtons[i].background = rounded(if (rate == vat) C_BLUE else C_NEUTRAL, 14)
            }
            for (rate in Replies.VAT_RATES) {
                val b = btn("$rate%", C_NEUTRAL) { vat = rate; paintVat() }
                b.contentDescription = "vat $rate"
                vatButtons.add(b)
                vatRow.addView(b, lp(0, dp(48), 1f, left = 2, right = 2))
            }
            paintVat()
            box.addView(vatRow, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val status = tv(if (vat < 0) "Stawka VAT w Excelu jest nietypowa: wybierz właściwą." else "", 14f, if (vat < 0) C_AMBER else C_SECONDARY)
            status.setPadding(0, dp(10), 0, dp(4))
            box.addView(status)
            panelStatus = status
            val save = btn("ZAPISZ ZMIANY", C_BLUE) {
                val err = Replies.validateEdit(name.text.toString(), unit.text.toString(), qty.text.toString(), price.text.toString(), vat)
                if (err != null) setPanelIdle(err, C_AMBER)
                else saveEdit(d, Replies.editPayload(d.row, d.name, code.text.toString(), name.text.toString(), qty.text.toString(), unit.text.toString(), vat, price.text.toString()))
            }
            save.contentDescription = "zapisz zmiany"
            val cancel = btn("ANULUJ", C_NEUTRAL) { closePanelCancelling() }
            cancel.contentDescription = "anuluj"
            panelButtons = listOf(save, cancel)
            box.addView(save, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 10))
            box.addView(cancel, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
        }
    }

    private fun saveEdit(d: Replies.ProductData, payload: String) {
        setPanelBusy("Zapisuję zmiany w Excelu…")
        client.request("EDITPROD", payload, ADDPROD_TIMEOUT_MS) { r ->
            when (val x = Replies.edit(r)) {
                is Replies.EditResult.Edited -> {
                    connOk = true
                    if (x.unchanged) toast("BEZ ZMIAN", C_SECONDARY, "Dane produktu są takie same jak w Excelu.")
                    else toast("ZAPISANO", C_GREEN, x.text, 4000L)
                    if (listSource == "csv") applyEditLocally(d, payload) else if (receiverProto >= 6) syncProducts()
                }
                is Replies.EditResult.Busy -> setPanelIdle(x.text, C_AMBER)
                is Replies.EditResult.Failed -> {
                    if (!r.ok) connOk = false
                    setPanelIdle(x.text, C_RED)
                }
            }
        }
    }

    /** Lista z pliku CSV nie odświeża się z komputera, więc po edycji poprawiamy ten jeden produkt na telefonie. */
    private fun applyEditLocally(d: Replies.ProductData, payload: String) {
        val f = payload.split("\t")
        if (f.size < 8) return
        val i = products.indexOfFirst { it.row == d.row }
        if (i < 0) return
        val old = products[i]
        val updated = old.copy(code = f[2], name = f[3], stock = f[4], unit = f[5], vat = f[6], price = f[7])
        val list = ArrayList(products)
        list[i] = updated
        setList(list, "csv", save = true)
    }

    // ------------------------------------------------------------------ lista produktów

    private fun cacheFile(source: String): File? {
        if (source == "csv") return File(filesDir, "produkty_plik.tsv")
        val host = prefs.getString("host", "").orEmpty().trim()
        if (host.isEmpty()) return null
        return File(filesDir, ProductSync.cacheFileName(host, prefs.getInt("port", DEFAULT_PORT)))
    }

    private fun loadSavedList() {
        val source = prefs.getString("source", "").orEmpty()
        val file = if (source.isEmpty()) null else cacheFile(source)
        val list = if (file != null) ProductSync.load(file) else emptyList()
        if (list.isNotEmpty()) {
            products = list
            index = ProductIndex(list)
            matcher = PhotoMatcher(list)
            listSource = source
            listAt = prefs.getLong("listAt", 0L)
            listInfo = prefs.getString("listInfo", "").orEmpty()
        }
    }

    /** Ustawia nową listę (z komputera albo z pliku) i zapisuje jej kopię na telefonie. */
    private fun setList(list: List<Product>, source: String, save: Boolean, info: String = listInfo) {
        products = list
        listVersion++
        index = ProductIndex(list)
        matcher = PhotoMatcher(list)
        listSource = source
        listAt = System.currentTimeMillis()
        listInfo = info
        prefs.edit().putString("source", source).putLong("listAt", listAt).putString("listInfo", info).apply()
        if (save) {
            val file = cacheFile(source)
            if (file != null) ioExecutor.execute { runCatching { ProductSync.save(file, list) } }
        }
        renderStatus()
        refreshResults()
    }

    private fun setLocalStock(row: Int, stock: String) {
        val i = products.indexOfFirst { it.row == row }
        if (i < 0 || products[i].stock == stock) return
        val updated = ArrayList(products)
        updated[i] = updated[i].copy(stock = stock)
        products = updated
        listVersion++
        index?.updateStock(row, stock)
        val file = cacheFile(listSource)
        if (file != null) ioExecutor.execute { runCatching { ProductSync.save(file, updated) } }
        refreshResults()
    }

    /** Pobiera całą listę z komputera porcjami (LISTALL), tak samo jak Skaner 4. */
    private fun syncProducts() {
        if (syncing) return
        if (receiverProto in 0..5) {
            syncError = "Odbiornik jest w starej wersji (potrzebny 3.3 lub nowszy)."
            renderStatus()
            return
        }
        if (prefs.getString("host", "").orEmpty().isBlank()) return
        syncing = true
        syncError = ""
        renderStatus()
        syncChunk(2, ArrayList(), ++syncGen)
    }

    private fun syncChunk(from: Int, acc: ArrayList<ProductSync.Chunk>, gen: Int) {
        val withCodes = receiverProto >= 8
        client.request("LISTALL", if (withCodes) "$from\t8" else from.toString(), LISTALL_TIMEOUT_MS) { r ->
            if (gen != syncGen) return@request
            val chunk = if (r.ok) ProductSync.parseChunk(r.f, withCodes) else null
            if (chunk == null) {
                syncing = false
                syncError = when {
                    !r.ok -> r.error
                    r.f.getOrNull(0) == "BUSY" -> ProtocolText.busyText(r.f.getOrNull(1))
                    r.f.getOrNull(0) == "ERR" -> ProtocolText.friendlyErr(r.f.getOrNull(1))
                    else -> "Odpowiedź komputera z listą produktów jest uszkodzona."
                }
                if (!r.ok) connOk = false
                renderStatus()
                refreshSettingsMessage()
                return@request
            }
            connOk = true
            acc.add(chunk)
            if (chunk.next == 0) {
                val merged = ProductSync.merge(acc)
                syncing = false
                if (merged.isEmpty() && products.isNotEmpty()) {
                    syncError = "Komputer przysłał pustą listę produktów (czy otwarty jest plik z Bazą?). Zostawiam poprzednią."
                    renderStatus()
                } else {
                    setList(merged, "pc", save = true, info = "")
                }
                refreshSettingsMessage()
            } else if (chunk.next > from && acc.size < MAX_LIST_CHUNKS) {
                syncChunk(chunk.next, acc, gen)
            } else {
                syncing = false
                syncError = "Lista produktów jest dłuższa niż oczekiwano. Odśwież jeszcze raz."
                renderStatus()
                refreshSettingsMessage()
            }
        }
    }

    // ------------------------------------------------------------------ import CSV

    private fun importCsvFrom(uri: Uri) {
        ioExecutor.execute {
            val bytes: ByteArray? = try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                null
            }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
            runOnUiThread { importCsvBytes(bytes, name) }
        }
    }

    /** Wywoływane na wątku głównym (także z testów). */
    internal fun importCsvBytes(bytes: ByteArray?, fileName: String = "") {
        if (bytes == null) {
            settingsMessage("Nie udało się odczytać pliku.", C_RED)
            return
        }
        if (bytes.size > MAX_CSV_BYTES) {
            settingsMessage("Plik jest za duży na listę produktów.", C_RED)
            return
        }
        val parsed = CsvImport.parse(bytes)
        val res = parsed.result
        if (res == null) {
            settingsMessage(parsed.error, C_RED)
            return
        }
        setList(res.products, "csv", save = true, info = fileName)
        settingsMessage(
            "Wczytano ${res.products.size} produktów z pliku (${res.charset}, separator „${if (res.delimiter == '\t') "tab" else res.delimiter.toString()}”). " +
                "Numery wierszy są z pliku: jeśli Baza w Excelu była potem zmieniana lub sortowana, komputer odrzuci operację z komunikatem „Lista nieaktualna”.",
            C_GREEN
        )
    }

    // ------------------------------------------------------------------ połączenie z komputerem

    private fun pollOnce() {
        if (pollInFlight || prefs.getString("host", "").orEmpty().isBlank()) {
            renderStatus()
            return
        }
        pollInFlight = true
        client.request("PING", "", POLL_TIMEOUT_MS) { r ->
            pollInFlight = false
            applyPing(r)
        }
    }

    internal fun applyPing(r: Reply) {
        val wasOk = connOk
        if (!r.ok || r.f.getOrNull(0) != "OK") {
            connOk = false
            renderStatus()
            return
        }
        connOk = true
        receiverProto = r.f.getOrNull(4)?.toIntOrNull() ?: 2
        val sheet = r.f.getOrNull(3).orEmpty()
        if (sheet == "ADD" || sheet == "REMOVE" || sheet == "NEWPROD" || sheet == "OTHER") excelSheet = sheet
        renderStatus()
        // pierwsze połączenie albo brak listy z komputera: pobierz listę
        val needList = products.isEmpty() || (listSource == "pc" && System.currentTimeMillis() - listAt > STALE_LIST_MS)
        if ((!wasOk || products.isEmpty()) && needList && receiverProto >= 6 && r.f.getOrNull(2) == "COM" && phase == Phase.LIVE) syncProducts()
    }

    private fun renderStatus() {
        val sb = StringBuilder()
        val host = prefs.getString("host", "").orEmpty()
        if (host.isBlank()) sb.append("○ brak adresu komputera")
        else if (connOk) {
            sb.append("● połączono")
            val m = when (excelSheet) { "ADD" -> "Dodawanie"; "REMOVE" -> "Usuwanie"; "NEWPROD" -> "Nowy produkt"; "OTHER" -> "inny arkusz"; else -> "" }
            if (m.isNotEmpty()) sb.append(" · Excel: ").append(m)
        } else sb.append("○ brak połączenia")
        sb.append('\n')
        if (syncing) sb.append("pobieram listę…")
        else if (syncError.isNotEmpty()) sb.append("błąd listy")
        else if (products.isEmpty()) sb.append("brak listy produktów")
        else sb.append("lista: ${products.size} (${listInfoShort()})")
        statusView.text = sb.toString()
        statusView.setTextColor(if (host.isNotBlank() && connOk) C_GREEN else C_SECONDARY)
    }

    // ------------------------------------------------------------------ ustawienia

    private var settingsMsg: TextView? = null

    private fun settingsMessage(text: String, color: Int) {
        val t = settingsMsg
        if (t != null && phase == Phase.PANEL) {
            t.text = text
            t.setTextColor(color)
        } else {
            toast("LISTA", color, text, 6000L)
        }
    }

    /** Po zakończeniu pobierania listy: ustawienia (jeśli otwarte) pokazują wynik zamiast starego „Pobieram…”. */
    private fun refreshSettingsMessage() {
        val t = settingsMsg ?: return
        if (phase != Phase.PANEL || syncing) return
        if (syncError.isNotEmpty()) {
            t.text = "Nie udało się pobrać listy: $syncError"
            t.setTextColor(C_RED)
        } else if (products.isEmpty()) {
            t.text = "Nie ma jeszcze listy produktów."
            t.setTextColor(C_SECONDARY)
        } else {
            t.text = "Lista: ${products.size} produktów (${listInfoShort()})."
            t.setTextColor(C_GREEN)
        }
    }

    private fun openSettings() {
        showPanel { box ->
            box.addView(tv("USTAWIENIA", 14f, C_BLUE, true))
            fun label(t: String) {
                val l = tv(t, 12f, C_SECONDARY)
                l.setPadding(dp(2), dp(12), 0, dp(2))
                box.addView(l)
            }
            label("Adres IP komputera z odbiornikiem")
            val ip = edit("np. 192.168.0.12", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, prefs.getString("host", "").orEmpty())
            ip.contentDescription = "adres ip"
            box.addView(ip)
            label("Port")
            val port = edit("5599", InputType.TYPE_CLASS_NUMBER, prefs.getInt("port", DEFAULT_PORT).toString())
            port.contentDescription = "port"
            box.addView(port)
            label("PIN (z okna odbiornika)")
            val pin = edit("PIN", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, prefs.getString("pin", "").orEmpty())
            pin.contentDescription = "pin"
            box.addView(pin)
            val msg = tv("", 14f, C_SECONDARY)
            msg.setPadding(0, dp(12), 0, dp(6))
            box.addView(msg)
            settingsMsg = msg
            panelStatus = msg

            fun save() {
                prefs.edit().putString("host", ip.text.toString().trim()).putInt("port", port.text.toString().trim().toIntOrNull() ?: DEFAULT_PORT)
                    .putString("pin", pin.text.toString().trim()).apply()
            }

            val find = btn("ZNAJDŹ KOMPUTER W SIECI", C_NEUTRAL) {
                setPanelBusy("Szukam komputera w sieci Wi-Fi…")
                discoveryExecutor.execute {
                    val found = runCatching { Discovery.find(Discovery.broadcastTargets(), DISCOVERY_MS) }.getOrDefault(emptyList())
                    runOnUiThread {
                        if (found.isEmpty()) setPanelIdle("Nie znalazłem komputera. Sprawdź, czy odbiornik działa i telefon jest w tej samej sieci Wi-Fi (albo wpisz adres IP ręcznie).", C_AMBER)
                        else {
                            ip.setText(found[0].ip)
                            port.setText(found[0].port.toString())
                            setPanelIdle("Znaleziono komputer: ${found[0].name} (${found[0].ip}). Wpisz PIN z okna odbiornika.", C_GREEN)
                        }
                    }
                }
            }
            find.contentDescription = "znajdź komputer"
            val sync = btn("POBIERZ LISTĘ Z KOMPUTERA", C_BLUE) {
                save()
                connOk = false
                setPanelBusy("Łączę się z komputerem…")
                client.request("PING", "", POLL_TIMEOUT_MS) { r ->
                    applyPing(r)
                    if (!connOk) setPanelIdle("Brak połączenia: " + (if (r.ok) ProtocolText.friendlyErr(r.f.getOrNull(1)) else r.error), C_RED)
                    else if (receiverProto in 0..5) setPanelIdle("Odbiornik jest w starej wersji (potrzebny 3.3 lub nowszy).", C_RED)
                    else {
                        setPanelIdle("Połączono. Pobieram listę produktów (kilka sekund)…", C_GREEN)
                        syncProducts()
                    }
                }
            }
            sync.contentDescription = "pobierz listę"
            val csv = btn("WCZYTAJ PLIK CSV Z EXCELA", C_NEUTRAL) { pickCsv.launch(arrayOf("*/*")) }
            csv.contentDescription = "wczytaj csv"
            val close = btn("ZAMKNIJ", C_NEUTRAL) { save(); settingsMsg = null; closePanel(); renderStatus() }
            close.contentDescription = "zamknij ustawienia"
            panelButtons = listOf(find, sync, csv, close)
            box.addView(find, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            box.addView(sync, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            box.addView(csv, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            val help = tv(
                "Plik CSV: w Excelu otwórz arkusz Baza i wybierz Plik > Zapisz jako > CSV (UTF-8). Przenieś plik na telefon i wybierz go tutaj. " +
                    "Lista z pliku służy do rozpoznawania; ilość i edycja nadal wymagają połączenia z komputerem.",
                12f, C_HINT
            )
            help.setPadding(0, dp(10), 0, dp(6))
            box.addView(help)
            box.addView(close, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, top = 8))
            msg.text = if (products.isEmpty()) "Nie ma jeszcze listy produktów." else "Lista: ${products.size} produktów (${listInfoShort()})."
        }
    }

    // ------------------------------------------------------------------ dla testów na emulatorze

    internal fun testConfigure(host: String, port: Int, pin: String) {
        prefs.edit().putString("host", host).putInt("port", port).putString("pin", pin).apply()
        connOk = false
        receiverProto = -1
        pollOnce()
    }

    internal fun testSetList(list: List<Product>) {
        setList(list, "pc", save = false)
    }

    internal fun testStatus(): String = statusView.text.toString()

    companion object {
        private const val PREFS = "foto"
        private const val DEFAULT_PORT = 5599
        private const val POLL_MS = 6000L
        private const val POLL_TIMEOUT_MS = 3500
        private const val SELECT_TIMEOUT_MS = 10000
        private const val ADDPROD_TIMEOUT_MS = 30000
        private const val LISTALL_TIMEOUT_MS = 20000
        private const val CANCEL_TIMEOUT_MS = 4000
        private const val DISCOVERY_MS = 2600
        private const val QTY_BUSY_RETRIES = 3
        private const val QTY_BUSY_DELAY_MS = 700L
        private const val MAX_LIST_CHUNKS = 20
        private const val MAX_MANUAL = 40
        private const val MAX_PHOTO = 8
        private const val MAX_CSV_BYTES = 20_000_000
        private const val STALE_LIST_MS = 5 * 60 * 1000L
        private const val HINT_LIVE = "Skieruj aparat na przód opakowania (napisy muszą być ostre i dobrze oświetlone)."

        /** Tylko do testów na emulatorze: false = nie uruchamiaj aparatu (propozycje wtedy podają testy). */
        @Volatile
        internal var cameraEnabled = true

        /** Czas oczekiwania na potwierdzenie zapisu ilości (testy mogą go skrócić). */
        internal var qtyTimeoutMs = 20000

        private val C_BG = Color.parseColor("#0B0F14")
        private val C_CARD = Color.parseColor("#171E26")
        private val C_INPUT = Color.parseColor("#222C36")
        private val C_TEXT = Color.WHITE
        private val C_SECONDARY = Color.parseColor("#A9B6C2")
        private val C_HINT = Color.parseColor("#6F7F8D")
        private val C_GREEN = Color.parseColor("#35B76A")
        private val C_RED = Color.parseColor("#E5484D")
        private val C_AMBER = Color.parseColor("#FFB300")
        private val C_BLUE = Color.parseColor("#3B8CF0")
        private val C_NEUTRAL = Color.parseColor("#2B3643")
    }
}
