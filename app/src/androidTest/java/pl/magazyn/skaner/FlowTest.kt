package pl.magazyn.skaner

import android.Manifest
import android.content.Context
import android.os.ParcelFileDescriptor
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** Atrapa odbiornika na komputerze: odpowiada tak, jak prawdziwy odbiornik (protokół z MainActivity). */
class MockPc(port: Int, private val handler: (String) -> String) {
    val received = CopyOnWriteArrayList<String>()

    @Volatile
    private var running = true
    private val server = ServerSocket(port)

    init {
        Thread {
            while (running) {
                try {
                    val s = server.accept()
                    s.soTimeout = 3000
                    val line = s.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: ""
                    received.add(line)
                    val reply = handler(line)
                    val out = s.getOutputStream()
                    out.write((reply + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    s.close()
                } catch (e: Exception) {
                    // zamknięcie serwera kończy pętlę
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { server.close() }
    }
}

/** Atrapa odbiornika w roli "wykrywanie komputera" (UDP 5598): odpowiada na SKANER?. */
class MockUdp(port: Int, private val reply: String) {
    @Volatile
    private var running = true
    private val socket = DatagramSocket(port, InetAddress.getByName("127.0.0.1"))
    val received = CopyOnWriteArrayList<String>()

    init {
        Thread {
            val buf = ByteArray(256)
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    val msg = String(p.data, 0, p.length, Charsets.UTF_8).trim()
                    received.add(msg)
                    if (msg == "SKANER?") {
                        val out = reply.toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(out, out.size, p.address, p.port))
                    }
                } catch (e: Exception) {
                    // zamknięcie gniazda kończy pętlę
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { socket.close() }
    }
}

@RunWith(AndroidJUnit4::class)
class FlowTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private var pc: MockPc? = null
    private var udp: MockUdp? = null

    private val code = "5900000000017"
    private val foundReply = "OK\tFOUND\tADD\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%"
    private val doneReply = "OK\tDONE\tDodano 2 szt. do: SOKOŁÓW PARÓWKI (było 25, jest 27)"

    @Before
    fun setUp() {
        MainActivity.pollingEnabled = false
        Discovery.targetsOverride = null
    }

    @After
    fun tearDown() {
        pc?.stop()
        udp?.stop()
        MainActivity.pollingEnabled = false
        Discovery.targetsOverride = null
    }

    private fun startPc(overrides: Map<String, String> = emptyMap()): MockPc {
        val mock = MockPc(5599) { line ->
            overrides[line] ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM\tADD\t3\t1"
                "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t3\t1"
                "1234|SCAN|$code" -> foundReply
                "1234|SCAN|5900000000099" -> "OK\tNOTFOUND\tADD"
                "1234|SCAN|5900000000031" -> "BUSY\tWAITING"
                "1234|SCAN|5900000000048" -> "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%"
                "1234|QTY|2" -> doneReply
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        return mock
    }

    private fun setPrefs(ip: String = "127.0.0.1", phoneQty: Boolean = true) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().clear()
            .putString("ip", ip)
            .putString("port", "5599")
            .putString("pin", "1234")
            .putBoolean("phoneQty", phoneQty)
            .commit()
    }

    private fun launch(): ActivityScenario<MainActivity> {
        val sc = ActivityScenario.launch(MainActivity::class.java)
        Thread.sleep(1500) // aparat/CameraX ma chwilę na start
        return sc
    }

    private fun text(sc: ActivityScenario<MainActivity>, id: Int): String {
        var s = ""
        sc.onActivity { s = it.findViewById<TextView>(id).text.toString() }
        return s
    }

    private fun visible(sc: ActivityScenario<MainActivity>, id: Int): Boolean {
        var v = false
        sc.onActivity { v = it.findViewById<View>(id).visibility == View.VISIBLE }
        return v
    }

    private fun click(sc: ActivityScenario<MainActivity>, id: Int) {
        sc.onActivity { it.findViewById<View>(id).performClick() }
    }

    private fun clickChild(sc: ActivityScenario<MainActivity>, containerId: Int, index: Int) {
        sc.onActivity { (it.findViewById<ViewGroup>(containerId)).getChildAt(index).performClick() }
    }

    private fun clickChipWithText(sc: ActivityScenario<MainActivity>, containerId: Int, label: String) {
        sc.onActivity {
            val g = it.findViewById<ViewGroup>(containerId)
            for (i in 0 until g.childCount) {
                val v = g.getChildAt(i)
                if (v is TextView && v.text.toString() == label) v.performClick()
            }
        }
    }

    private fun childCount(sc: ActivityScenario<MainActivity>, id: Int): Int {
        var n = 0
        sc.onActivity { n = it.findViewById<ViewGroup>(id).childCount }
        return n
    }

    private fun childText(sc: ActivityScenario<MainActivity>, id: Int, index: Int): String {
        var s = ""
        sc.onActivity { s = (it.findViewById<ViewGroup>(id).getChildAt(index) as TextView).text.toString() }
        return s
    }

    private fun setText(sc: ActivityScenario<MainActivity>, id: Int, value: String) {
        sc.onActivity { it.findViewById<EditText>(id).setText(value) }
    }

    private fun textColor(sc: ActivityScenario<MainActivity>, id: Int): Int {
        var c = 0
        sc.onActivity { c = it.findViewById<TextView>(id).currentTextColor }
        return c
    }

    private fun waitFor(desc: String, timeoutMs: Long = 8000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(150)
        }
        throw AssertionError("Przekroczono czas oczekiwania: $desc")
    }

    private fun shot(name: String) {
        Thread.sleep(400)
        val ua = InstrumentationRegistry.getInstrumentation().uiAutomation
        val pfd = ua.executeShellCommand("screencap -p /sdcard/Download/$name.png")
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    // ---------------------------------------------------------------- testy

    @Test
    fun a_ustawienia_ping_pokazuje_polaczono() {
        startPc()
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.saveBtn)
        waitFor("wynik testu połączenia") { text(sc, R.id.settingsStatus).contains("Połączono") }
        assertTrue(text(sc, R.id.settingsStatus).contains("widzi Excela"))
        assertEquals("● Połączono", text(sc, R.id.statusChip))
        shot("01_ustawienia")
        assertTrue(pc!!.received.contains("1234|PING|FULL"))
        sc.close()
    }

    @Test
    fun b_skan_znaleziony_karta_ilosc_i_zapis() {
        val mock = startPc()
        setPrefs()
        val sc = launch()
        shot("02_start")

        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        assertEquals("DODAWANIE", text(sc, R.id.modeChip))
        val info = text(sc, R.id.infoView)
        assertTrue(info, info.contains("Stan: 25 szt."))
        assertTrue(info, info.contains("cena: 4,5 zł"))
        assertTrue(info, info.contains("VAT 5%"))
        assertTrue(visible(sc, R.id.qtyRow))
        assertEquals("DODAJ", text(sc, R.id.confirmBtn))
        assertEquals("szt.", text(sc, R.id.unitView))
        assertEquals("1", text(sc, R.id.qtyInput))
        shot("03_karta_dodawanie")

        click(sc, R.id.plusBtn)
        assertEquals("2", text(sc, R.id.qtyInput))
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie zapisu") { text(sc, R.id.modeChip) == "DODANO" }
        assertTrue(text(sc, R.id.nameView).contains("Dodano 2 szt."))
        assertTrue(mock.received.contains("1234|QTY|2"))
        assertTrue(text(sc, R.id.recentView).contains("Dodano 2 szt."))
        shot("04_gotowe")

        waitFor("powrót do podglądu aparatu", 6000) { !visible(sc, R.id.cardGroup) && visible(sc, R.id.idleGroup) }
        sc.close()
    }

    @Test
    fun c_skan_nieznany_kod() {
        startPc()
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode("5900000000099") }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        assertTrue(text(sc, R.id.nameView).contains("5900000000099"))
        assertFalse(visible(sc, R.id.qtyRow))
        assertTrue(visible(sc, R.id.confirmBtn))
        assertEquals("DODAJ NOWY PRODUKT", text(sc, R.id.confirmBtn))
        shot("05_nie_ma_w_bazie")
        sc.close()
    }

    @Test
    fun d_kursor_czeka_w_polu_ilosc() {
        startPc()
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode("5900000000031") }
        waitFor("karta: czekaj") { text(sc, R.id.modeChip) == "CZEKAJ" }
        assertEquals("Kod nie został wpisany", text(sc, R.id.nameView))
        assertTrue(text(sc, R.id.infoView).contains("wpisz ilość"))
        shot("06_czekaj")
        sc.close()
    }

    @Test
    fun e_brak_polaczenia_z_komputerem() {
        setPrefs() // bez uruchomionej atrapy komputera
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta: błąd połączenia") { text(sc, R.id.modeChip) == "BŁĄD" }
        assertTrue(text(sc, R.id.nameView).contains(code))
        assertEquals("● Brak połączenia", text(sc, R.id.statusChip))
        shot("07_brak_polaczenia")
        sc.close()
    }

    @Test
    fun f_anuluj_wysyla_cancel_i_chowa_karte() {
        val mock = startPc()
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.cancelBtn)
        waitFor("ukrycie karty") { !visible(sc, R.id.cardGroup) }
        waitFor("polecenie CANCEL") { mock.received.contains("1234|CANCEL|") }
        sc.close()
    }

    @Test
    fun g_bez_ilosci_na_telefonie_tylko_informacja() {
        startPc()
        setPrefs(phoneQty = false)
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        assertFalse(visible(sc, R.id.qtyRow))
        assertFalse(visible(sc, R.id.confirmBtn))
        assertTrue(text(sc, R.id.modeChip).startsWith("ZNALEZIONO"))
        sc.close()
    }

    @Test
    fun h_minus_nie_schodzi_ponizej_jednego_a_zero_jest_odrzucone() {
        val mock = startPc()
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.minusBtn)
        assertEquals("1", text(sc, R.id.qtyInput))
        sc.onActivity { it.findViewById<EditText>(R.id.qtyInput).setText("0") }
        click(sc, R.id.confirmBtn)
        assertEquals("Wpisz ilość większą od zera.", text(sc, R.id.infoView))
        Thread.sleep(500)
        assertFalse(mock.received.any { it.contains("|QTY|") })
        sc.close()
    }

    @Test
    fun i_blad_zapisu_ilosci_zostawia_karte_i_pokazuje_powod() {
        startPc(mapOf("1234|QTY|1" to "ERR\tExcel nie przyjął ilości. Sprawdź komunikat na komputerze."))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.confirmBtn)
        waitFor("komunikat o błędzie") { text(sc, R.id.infoView).contains("Excel nie przyjął ilości") }
        assertTrue(visible(sc, R.id.qtyRow))
        sc.close()
    }

    @Test
    fun j_brak_adresu_otwiera_ustawienia() {
        setPrefs(ip = "")
        val sc = launch()
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        assertEquals("● Nie skonfigurowano", text(sc, R.id.statusChip))
        shot("08_pierwsze_uruchomienie")
        sc.close()
    }

    // ---------------------------------------------------------------- wersja 3

    @Test
    fun k_przelacznik_trybu_wysyla_mode_i_podswietla_przycisk() {
        val mock = startPc(mapOf("1234|MODE|REMOVE" to "OK\tMODE\tREMOVE", "1234|MODE|ADD" to "OK\tMODE\tADD"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.modeRemoveBtn)
        waitFor("tryb USUWANIE") { mock.received.contains("1234|MODE|REMOVE") && textColor(sc, R.id.modeRemoveBtn) == Color.WHITE }
        assertTrue(textColor(sc, R.id.modeAddBtn) != Color.WHITE)
        shot("09_tryb_usuwanie")
        click(sc, R.id.modeAddBtn)
        waitFor("tryb DODAWANIE") { mock.received.contains("1234|MODE|ADD") && textColor(sc, R.id.modeAddBtn) == Color.WHITE }
        assertTrue(textColor(sc, R.id.modeRemoveBtn) != Color.WHITE)
        sc.close()
    }

    @Test
    fun l_okresowy_ping_pokazuje_tryb_z_komputera() {
        startPc(mapOf("1234|PING|" to "OK\tPING\tCOM\tREMOVE\t3\t1"))
        setPrefs()
        MainActivity.pollingEnabled = true
        val sc = launch()
        waitFor("tryb z komputera") { textColor(sc, R.id.modeRemoveBtn) == Color.WHITE }
        assertEquals("● Połączono", text(sc, R.id.statusChip))
        sc.close()
    }

    @Test
    fun m_nowy_produkt_z_telefonu() {
        val line = "1234|ADDPROD|5900000000099\tNOWA BUŁKA\t12\tszt.\t5\t1.2"
        val mock = startPc(mapOf(line to "OK\tADDED\tDodano do bazy: NOWA BUŁKA (5900000000099), wiersz 9"))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode("5900000000099") }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.confirmBtn)
        waitFor("formularz nowego produktu") { visible(sc, R.id.newProdOverlay) }
        assertEquals("5900000000099", text(sc, R.id.npCode))
        assertEquals("1", text(sc, R.id.npQty))
        assertEquals("szt.", text(sc, R.id.npUnit))

        click(sc, R.id.npAddBtn)
        assertEquals("Wpisz nazwę produktu.", text(sc, R.id.npStatus))
        setText(sc, R.id.npName, "NOWA BUŁKA")
        click(sc, R.id.npAddBtn)
        assertEquals("Wpisz cenę brutto (może być 0).", text(sc, R.id.npStatus))
        Thread.sleep(300)
        assertFalse(mock.received.any { it.contains("|ADDPROD|") })

        setText(sc, R.id.npPrice, "1,2")
        setText(sc, R.id.npQty, "12")
        clickChipWithText(sc, R.id.npVatRow, "5%")
        shot("10_nowy_produkt")
        click(sc, R.id.npAddBtn)
        waitFor("potwierdzenie dodania") { text(sc, R.id.modeChip) == "DODANO DO BAZY" }
        assertTrue(text(sc, R.id.nameView).contains("NOWA BUŁKA"))
        assertFalse(visible(sc, R.id.newProdOverlay))
        assertTrue(mock.received.contains(line))
        sc.close()
    }

    @Test
    fun n_nowy_produkt_blad_z_komputera_zostaje_w_formularzu() {
        val line = "1234|ADDPROD|\tSER\t1\tkg\t23\t10"
        startPc(mapOf(line to "ERR\tNazwa nie może zaczynać się od znaku = + - lub @."))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode("5900000000099") }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.confirmBtn)
        waitFor("formularz") { visible(sc, R.id.newProdOverlay) }
        setText(sc, R.id.npCode, "")
        setText(sc, R.id.npName, "SER")
        setText(sc, R.id.npPrice, "10")
        clickChipWithText(sc, R.id.npUnitRow, "kg")
        assertEquals("kg", text(sc, R.id.npUnit))
        click(sc, R.id.npAddBtn)
        waitFor("komunikat o bledzie") { text(sc, R.id.npStatus).contains("Nazwa nie może") }
        assertTrue(visible(sc, R.id.newProdOverlay))
        click(sc, R.id.npCancelBtn)
        assertFalse(visible(sc, R.id.newProdOverlay))
        sc.close()
    }

    @Test
    fun o_szukanie_po_nazwie_wybor_i_dodanie_ilosci() {
        val list = "OK\tLIST\t2\t2\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%\t17\tPARÓWKI CIENKIE\t3\tszt.\t6\t8%"
        val mock = startPc(mapOf("1234|SEARCH|parowki" to list, "1234|SELECT|2" to foundReply))
        setPrefs()
        val sc = launch()
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "parowki")
        click(sc, R.id.searchGoBtn)
        waitFor("lista wyników") { childCount(sc, R.id.searchResults) == 2 }
        assertTrue(childText(sc, R.id.searchResults, 0).contains("SOKOŁÓW PARÓWKI"))
        assertTrue(childText(sc, R.id.searchResults, 0).contains("stan: 25 szt."))
        assertTrue(childText(sc, R.id.searchResults, 1).contains("PARÓWKI CIENKIE"))
        assertTrue(text(sc, R.id.searchStatus).contains("Znaleziono: 2"))
        shot("11_szukanie")

        clickChild(sc, R.id.searchResults, 0)
        waitFor("karta wybranego produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        assertFalse(visible(sc, R.id.searchOverlay))
        assertTrue(mock.received.contains("1234|SELECT|2"))
        assertTrue(visible(sc, R.id.qtyRow))
        click(sc, R.id.plusBtn)
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie zapisu") { text(sc, R.id.modeChip) == "DODANO" }
        assertTrue(mock.received.contains("1234|QTY|2"))
        sc.close()
    }

    @Test
    fun p_szukanie_bez_wynikow_i_za_krotki_tekst() {
        val mock = startPc(mapOf("1234|SEARCH|zzzz" to "OK\tLIST\t0"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "a")
        click(sc, R.id.searchGoBtn)
        assertEquals("Wpisz co najmniej 2 znaki.", text(sc, R.id.searchStatus))
        setText(sc, R.id.searchInput, "zzzz")
        click(sc, R.id.searchGoBtn)
        waitFor("brak wyników") { text(sc, R.id.searchStatus).contains("Nie znaleziono") }
        assertEquals(0, childCount(sc, R.id.searchResults))
        assertTrue(mock.received.contains("1234|SEARCH|zzzz"))
        assertFalse(mock.received.contains("1234|SEARCH|a"))
        click(sc, R.id.searchCloseBtn)
        assertFalse(visible(sc, R.id.searchOverlay))
        sc.close()
    }

    @Test
    fun q_cofnij_ostatnia_operacje() {
        val mock = startPc(
            mapOf(
                "1234|UNDOINFO|" to "OK\tUNDOINFO\tDODANO 2 szt.: SOKOŁÓW PARÓWKI. Stan teraz 27 szt., po cofnięciu 25 szt.",
                "1234|UNDO|" to "OK\tUNDONE\tCofnięto: DODANO 2 szt. - SOKOŁÓW PARÓWKI"
            )
        )
        setPrefs()
        val sc = launch()
        click(sc, R.id.undoBtn)
        waitFor("karta cofania") { text(sc, R.id.modeChip) == "COFNIJ OSTATNIĄ OPERACJĘ" }
        assertEquals("COFNIJ", text(sc, R.id.confirmBtn))
        assertTrue(text(sc, R.id.infoView).contains("po cofnięciu 25 szt."))
        shot("12_cofnij")
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie cofnięcia") { text(sc, R.id.modeChip) == "COFNIĘTO" }
        assertTrue(text(sc, R.id.nameView).contains("Cofnięto: DODANO 2 szt."))
        assertTrue(mock.received.contains("1234|UNDO|"))
        sc.close()
    }

    @Test
    fun r_cofnij_gdy_nie_ma_czego_cofac() {
        startPc(mapOf("1234|UNDOINFO|" to "OK\tNOUNDO"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.undoBtn)
        waitFor("karta: nie ma czego cofać") { text(sc, R.id.nameView) == "Nie ma czego cofać" }
        assertFalse(visible(sc, R.id.confirmBtn))
        sc.close()
    }

    @Test
    fun r2_cofnij_gdy_brak_modulu_makr() {
        val mock = startPc(mapOf("1234|UNDOINFO|" to "ERR\tCofanie z telefonu wymaga dodatkowego modułu makr w Excelu (KOD 7 - patrz instrukcja)."))
        setPrefs()
        val sc = launch()
        click(sc, R.id.undoBtn)
        waitFor("karta: brak modułu") { text(sc, R.id.modeChip) == "BŁĄD" }
        assertTrue(text(sc, R.id.infoView).contains("KOD 7"))
        assertTrue(mock.received.contains("1234|UNDOINFO|"))
        sc.close()
    }

    @Test
    fun s_znajdz_komputer_w_sieci() {
        startPc()
        udp = MockUdp(5598, "SKANER!\tKASA-PC\t5599\t3")
        Discovery.targetsOverride = listOf(InetAddress.getByName("127.0.0.1"))
        setPrefs(ip = "")
        val sc = launch()
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.findBtn)
        waitFor("adres znalezionego komputera") { text(sc, R.id.ipInput) == "127.0.0.1" }
        assertEquals("5599", text(sc, R.id.portInput))
        waitFor("test połączenia po znalezieniu") { text(sc, R.id.settingsStatus).contains("Połączono") }
        assertTrue(udp!!.received.contains("SKANER?"))
        assertEquals("● Połączono", text(sc, R.id.statusChip))
        shot("13_znaleziono_komputer")
        sc.close()
    }

    @Test
    fun t_znajdz_komputer_gdy_nikt_nie_odpowiada() {
        Discovery.targetsOverride = listOf(InetAddress.getByName("127.0.0.1"))
        setPrefs(ip = "")
        val sc = launch()
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.findBtn)
        waitFor("komunikat o braku komputera", 12000) { text(sc, R.id.settingsStatus).contains("Nie znalazłem komputera") }
        assertEquals("", text(sc, R.id.ipInput))
        sc.close()
    }

    @Test
    fun u_stary_odbiornik_ostrzezenie_i_stary_komunikat_o_nieznanym_kodzie() {
        startPc(mapOf("1234|PING|FULL" to "OK\tPING\tCOM"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.saveBtn)
        waitFor("ostrzeżenie o starej wersji") { text(sc, R.id.settingsStatus).contains("stara wersja odbiornika") }
        click(sc, R.id.closeBtn)
        sc.onActivity { it.onCode("5900000000099") }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        assertFalse(visible(sc, R.id.confirmBtn))
        assertTrue(text(sc, R.id.infoView).contains("Odpowiedz tam"))
        sc.close()
    }

    @Test
    fun v_brak_modulu_makr_jest_zgloszony_w_ustawieniach() {
        startPc(mapOf("1234|PING|FULL" to "OK\tPING\tCOM\tADD\t3\t0"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.saveBtn)
        waitFor("informacja o KOD 7") { text(sc, R.id.settingsStatus).contains("KOD 7") }
        sc.close()
    }

    @Test
    fun w_ulamki_tylko_dla_kg_i_innych_miar_ulamkowych() {
        val mock = startPc(mapOf("1234|QTY|1.5" to "OK\tDONE\tDodano 1.5 kg do: BANANY (było 1.5, jest 3)"))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu (szt.)") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        setText(sc, R.id.qtyInput, "1,5")
        click(sc, R.id.confirmBtn)
        assertTrue(text(sc, R.id.infoView).contains("liczbę całkowitą"))
        Thread.sleep(300)
        assertFalse(mock.received.any { it.contains("|QTY|") })
        click(sc, R.id.cancelBtn)
        waitFor("ukrycie karty") { !visible(sc, R.id.cardGroup) }

        Thread.sleep(1600)
        sc.onActivity { it.onCode("5900000000048") }
        waitFor("karta produktu (kg)") { text(sc, R.id.nameView) == "BANANY" }
        setText(sc, R.id.qtyInput, "1,5")
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie zapisu") { text(sc, R.id.modeChip) == "DODANO" }
        assertTrue(mock.received.contains("1234|QTY|1.5"))
        sc.close()
    }
}
