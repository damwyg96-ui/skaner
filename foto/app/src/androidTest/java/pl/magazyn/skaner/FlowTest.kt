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
    private val foundReply = "OK\tFOUND\tADD\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%\t2\t5900000000017"
    private val doneReply = "OK\tDONE\tDodano 2 szt. do: SOKOŁÓW PARÓWKI (było 25, jest 27)"

    @Before
    fun setUp() {
        MainActivity.pollingEnabled = false
        Discovery.targetsOverride = null
        clearProductCache()
    }

    @After
    fun tearDown() {
        pc?.stop()
        udp?.stop()
        MainActivity.pollingEnabled = false
        MainActivity.scanTimeoutMs = 6000
        MainActivity.qtyTimeoutMs = 20000
        MainActivity.qtyBusyRetries = 3
        MainActivity.qtyBusyDelayMs = 700L
        Discovery.targetsOverride = null
        clearProductCache()
    }

    /** Kopia listy produktów na telefonie przeżywa między testami (ten sam adres 127.0.0.1), więc każdy test zaczyna bez niej. */
    private fun clearProductCache() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("produkty_") }?.forEach { it.delete() }
    }

    private fun startPc(overrides: Map<String, String> = emptyMap()): MockPc {
        val mock = MockPc(5599) { line ->
            overrides[line] ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM\tADD\t5\t1"
                "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t5\t1"
                "1234|SCAN|$code" -> foundReply
                "1234|SCAN|5900000000099" -> "OK\tNOTFOUND\tADD"
                "1234|SCAN|5900000000031" -> "BUSY\tWAITING"
                "1234|SCAN|5900000000048" -> "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%\t3\t"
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
        assertTrue(info, info.contains("cena netto: 4,5 zł"))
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
    fun i_blad_zapisu_ilosci_pokazuje_karte_bledu_z_powodem_i_blokuje_skanowanie() {
        val mock = startPc(mapOf("1234|QTY|1" to "ERR\tExcel nie przyjął ilości. Sprawdź komunikat na komputerze."))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.confirmBtn)
        waitFor("karta błędu zapisu") { text(sc, R.id.modeChip) == "NIE ZAPISANO" }
        assertEquals("SOKOŁÓW PARÓWKI", text(sc, R.id.nameView))
        val info = text(sc, R.id.infoView)
        assertTrue(info, info.contains("Excel nie przyjął ilości"))
        assertTrue(info, info.contains("Nic nie zostało zapisane"))
        assertFalse(visible(sc, R.id.qtyRow))
        assertEquals("PONÓW ZAPIS", text(sc, R.id.confirmBtn))
        assertTrue(text(sc, R.id.recentView).contains("Nie zapisano"))
        shot("20_blad_zapisu")
        // dopóki błąd nie jest odrzucony, kolejne skany są ignorowane (nie ma jak pomylić produktów)
        val scans = mock.received.count { it.contains("|SCAN|") }
        sc.onActivity { it.onCode("5900000000048") }
        Thread.sleep(600)
        assertEquals(scans, mock.received.count { it.contains("|SCAN|") })
        // Odrzuć: czyści oczekujący kod w Excelu i zamyka kartę
        val cancels = countOf(mock, "1234|CANCEL|")
        click(sc, R.id.cancelBtn)
        waitFor("ukrycie karty błędu") { !visible(sc, R.id.cardGroup) }
        waitFor("CANCEL po odrzuceniu") { countOf(mock, "1234|CANCEL|") > cancels }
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
        assertEquals("Wpisz cenę netto (może być 0).", text(sc, R.id.npStatus))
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
        startPc(mapOf("1234|PING|FULL" to "OK\tPING\tCOM\tADD\t6\t0"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.saveBtn)
        waitFor("informacja o makrach") { text(sc, R.id.settingsStatus).contains("makr z pliku Szablon_magazyn_skaner_v15") }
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

    // ---------------------------------------------------------------- edycja produktu (3.1)

    private val product = "OK\tPRODUCT\t2\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%"

    @Test
    fun x_edytuj_produkt_z_karty() {
        val editLine = "1234|EDITPROD|2\tSOKOŁÓW PARÓWKI\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t5\t5.25"
        val mock = startPc(mapOf("1234|GETPROD|2" to product, editLine to "OK\tEDITED\tZapisano zmiany w: SOKOŁÓW PARÓWKI (cena)"))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        assertTrue(visible(sc, R.id.editBtn))
        click(sc, R.id.editBtn)
        waitFor("formularz edycji") { visible(sc, R.id.newProdOverlay) }
        assertEquals("Edytuj produkt", text(sc, R.id.npTitle))
        assertEquals("ZAPISZ ZMIANY", text(sc, R.id.npAddBtn))
        assertEquals("5900000000017", text(sc, R.id.npCode))
        assertEquals("SOKOŁÓW PARÓWKI", text(sc, R.id.npName))
        assertEquals("25", text(sc, R.id.npQty))
        assertEquals("szt.", text(sc, R.id.npUnit))
        assertEquals("4,5", text(sc, R.id.npPrice))
        assertTrue(mock.received.indexOf("1234|CANCEL|") in 0 until mock.received.indexOf("1234|GETPROD|2"))

        setText(sc, R.id.npPrice, "5,25")
        shot("14_edycja_produktu")
        click(sc, R.id.npAddBtn)
        waitFor("potwierdzenie zapisu") { text(sc, R.id.modeChip) == "ZAPISANO" }
        assertTrue(text(sc, R.id.nameView).contains("(cena)"))
        assertFalse(visible(sc, R.id.newProdOverlay))
        assertTrue(mock.received.contains(editLine))
        sc.close()
    }

    @Test
    fun y_edytuj_produkt_przez_wyszukiwanie_i_anuluj() {
        val list = "OK\tLIST\t1\t2\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%"
        val mock = startPc(mapOf("1234|SEARCH|parowki" to list, "1234|GETPROD|2" to product))
        setPrefs()
        val sc = launch()
        click(sc, R.id.editSearchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        assertEquals("Edytuj produkt", text(sc, R.id.searchTitle))
        setText(sc, R.id.searchInput, "parowki")
        click(sc, R.id.searchGoBtn)
        waitFor("lista wyników") { childCount(sc, R.id.searchResults) == 1 }
        assertTrue(text(sc, R.id.searchStatus).contains("do edycji"))
        clickChild(sc, R.id.searchResults, 0)
        waitFor("formularz edycji") { visible(sc, R.id.newProdOverlay) }
        assertFalse(visible(sc, R.id.searchOverlay))
        assertEquals("Edytuj produkt", text(sc, R.id.npTitle))
        assertEquals("SOKOŁÓW PARÓWKI", text(sc, R.id.npName))
        click(sc, R.id.npCancelBtn)
        assertFalse(visible(sc, R.id.newProdOverlay))
        Thread.sleep(300)
        assertFalse(mock.received.any { it.contains("|EDITPROD|") })
        assertFalse(mock.received.any { it.contains("|SELECT|") })
        sc.close()
    }

    @Test
    fun z_edycja_nietypowy_vat_i_blad_z_komputera() {
        val editLine = "1234|EDITPROD|2\tSOKOŁÓW PARÓWKI\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t23\t4.5"
        val mock = startPc(
            mapOf(
                "1234|GETPROD|2" to "OK\tPRODUCT\t2\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\tzw.",
                editLine to "ERR\tInny produkt ma już ten kod: SER."
            )
        )
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.editBtn)
        waitFor("formularz edycji") { visible(sc, R.id.newProdOverlay) }
        assertTrue(text(sc, R.id.npStatus).contains("nietypowa"))
        click(sc, R.id.npAddBtn)
        assertEquals("Wybierz stawkę VAT.", text(sc, R.id.npStatus))
        Thread.sleep(300)
        assertFalse(mock.received.any { it.contains("|EDITPROD|") })
        clickChipWithText(sc, R.id.npVatRow, "23%")
        click(sc, R.id.npAddBtn)
        waitFor("komunikat o błędzie") { text(sc, R.id.npStatus).contains("Inny produkt ma już ten kod") }
        assertTrue(visible(sc, R.id.newProdOverlay))
        assertTrue(mock.received.contains(editLine))
        sc.close()
    }

    @Test
    fun za_edycja_bez_zmian_i_blad_pobrania_danych() {
        val same = "1234|EDITPROD|2\tSOKOŁÓW PARÓWKI\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t5\t4.5"
        startPc(mapOf("1234|GETPROD|2" to product, same to "OK\tEDITED\tBez zmian."))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.editBtn)
        waitFor("formularz edycji") { visible(sc, R.id.newProdOverlay) }
        click(sc, R.id.npAddBtn)
        waitFor("informacja o braku zmian") { text(sc, R.id.modeChip) == "BEZ ZMIAN" }
        sc.close()
        pc?.stop()
    }

    @Test
    fun zb_edycja_gdy_produktu_nie_ma_juz_w_bazie() {
        startPc(mapOf("1234|GETPROD|2" to "ERR\tTego produktu nie ma już w Bazie. Wyszukaj ponownie."))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode(code) }
        waitFor("karta produktu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.editBtn)
        waitFor("karta z błędem") { text(sc, R.id.modeChip) == "BŁĄD" }
        assertTrue(text(sc, R.id.infoView).contains("nie ma już w Bazie"))
        assertFalse(visible(sc, R.id.newProdOverlay))
        sc.close()
    }

    // ---------------------------------------------------------------- tryb Nowy produkt (3.2)

    @Test
    fun zc_tryb_nowy_produkt_przelacza_excela_i_otwiera_formularz() {
        val line = "1234|ADDPROD|\tCIASTO DROŻDŻOWE\t3\tszt.\t5\t8.5"
        val mock = startPc(
            mapOf(
                "1234|MODE|NEWPROD" to "OK\tMODE\tNEWPROD",
                line to "OK\tADDED\tDodano do bazy: CIASTO DROŻDŻOWE (bez kodu), wiersz 9"
            )
        )
        setPrefs()
        val sc = launch()
        click(sc, R.id.modeNewBtn)
        waitFor("formularz nowego produktu") { visible(sc, R.id.newProdOverlay) }
        assertEquals("Nowy produkt", text(sc, R.id.npTitle))
        assertEquals("", text(sc, R.id.npCode))
        assertTrue(mock.received.contains("1234|MODE|NEWPROD"))
        setText(sc, R.id.npName, "CIASTO DROŻDŻOWE")
        setText(sc, R.id.npQty, "3")
        setText(sc, R.id.npPrice, "8,5")
        clickChipWithText(sc, R.id.npVatRow, "5%")
        click(sc, R.id.npAddBtn)
        waitFor("potwierdzenie dodania") { text(sc, R.id.modeChip) == "DODANO DO BAZY" }
        assertFalse(visible(sc, R.id.newProdOverlay))
        assertTrue(mock.received.contains(line))
        sc.close()
    }

    @Test
    fun zd_w_trybie_nowy_produkt_nieznany_kod_od_razu_otwiera_formularz_a_skan_wypelnia_tylko_puste_pole() {
        val mock = startPc(
            mapOf(
                "1234|MODE|NEWPROD" to "OK\tMODE\tNEWPROD",
                "1234|SCAN|5900000000099" to "OK\tNOTFOUND\tNEWPROD"
            )
        )
        setPrefs()
        val sc = launch()
        click(sc, R.id.modeNewBtn)
        waitFor("formularz nowego produktu") { visible(sc, R.id.newProdOverlay) }
        click(sc, R.id.npCancelBtn)
        waitFor("zamknięcie formularza") { !visible(sc, R.id.newProdOverlay) }
        assertTrue(text(sc, R.id.idleHint).contains("Nowy produkt"))
        shot("15_tryb_nowy_produkt")

        sc.onActivity { it.onCode("5900000000099") }
        waitFor("formularz z zeskanowanym kodem") { visible(sc, R.id.newProdOverlay) && text(sc, R.id.npCode) == "5900000000099" }
        assertEquals("Nowy produkt", text(sc, R.id.npTitle))
        assertFalse(text(sc, R.id.modeChip) == "NIE MA W BAZIE")

        // kod już wpisany - kolejny skan go nie nadpisuje i nie jest wysyłany do komputera
        sc.onActivity { it.onCode(code) }
        Thread.sleep(400)
        assertEquals("5900000000099", text(sc, R.id.npCode))
        assertFalse(mock.received.contains("1234|SCAN|$code"))

        // puste pole kodu - skan je wypełnia (też bez wysyłania do komputera)
        setText(sc, R.id.npCode, "")
        sc.onActivity { it.onCode("5900000000055") }
        waitFor("kod z aparatu w formularzu") { text(sc, R.id.npCode) == "5900000000055" }
        assertTrue(text(sc, R.id.npStatus).contains("5900000000055"))
        assertFalse(mock.received.contains("1234|SCAN|5900000000055"))
        sc.close()
    }

    @Test
    fun ze_w_trybie_nowy_produkt_znany_kod_pokazuje_ze_jest_w_bazie_i_pozwala_edytowac() {
        val mock = startPc(
            mapOf(
                "1234|MODE|NEWPROD" to "OK\tMODE\tNEWPROD",
                "1234|SCAN|$code" to "OK\tFOUND\tNEWPROD\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%\t2\t5900000000017",
                "1234|GETPROD|2" to "OK\tPRODUCT\t2\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%"
            )
        )
        setPrefs()
        val sc = launch()
        click(sc, R.id.modeNewBtn)
        waitFor("formularz nowego produktu") { visible(sc, R.id.newProdOverlay) }
        click(sc, R.id.npCancelBtn)
        waitFor("zamknięcie formularza") { !visible(sc, R.id.newProdOverlay) }

        sc.onActivity { it.onCode(code) }
        waitFor("karta: już jest w bazie") { text(sc, R.id.modeChip) == "JUŻ JEST W BAZIE" }
        assertEquals("SOKOŁÓW PARÓWKI", text(sc, R.id.nameView))
        assertEquals("EDYTUJ PRODUKT", text(sc, R.id.confirmBtn))
        assertFalse(visible(sc, R.id.qtyRow))
        assertFalse(visible(sc, R.id.editBtn))
        assertFalse(visible(sc, R.id.newProdOverlay))
        shot("16_juz_jest_w_bazie")

        click(sc, R.id.confirmBtn)
        waitFor("formularz edycji") { visible(sc, R.id.newProdOverlay) }
        assertEquals("Edytuj produkt", text(sc, R.id.npTitle))
        assertEquals("SOKOŁÓW PARÓWKI", text(sc, R.id.npName))
        assertTrue(mock.received.contains("1234|GETPROD|2"))
        sc.close()
    }

    @Test
    fun zf_szukanie_w_trybie_nowy_produkt_podpowiada_inny_tryb() {
        val mock = startPc(mapOf("1234|MODE|NEWPROD" to "OK\tMODE\tNEWPROD"))
        setPrefs()
        val sc = launch()
        click(sc, R.id.modeNewBtn)
        waitFor("formularz nowego produktu") { visible(sc, R.id.newProdOverlay) }
        click(sc, R.id.npCancelBtn)
        waitFor("zamknięcie formularza") { !visible(sc, R.id.newProdOverlay) }
        click(sc, R.id.searchBtn)
        waitFor("podpowiedź o trybie") { text(sc, R.id.modeChip) == "WYBIERZ TRYB" }
        assertFalse(visible(sc, R.id.searchOverlay))
        assertFalse(mock.received.any { it.contains("|SEARCH|") })
        sc.close()
    }

    @Test
    fun zg_starszy_odbiornik_bez_trybu_nowy_produkt_ostrzezenie_i_komunikat() {
        startPc(
            mapOf(
                "1234|PING|FULL" to "OK\tPING\tCOM\tADD\t4\t1",
                "1234|MODE|NEWPROD" to "ERR\tNieznany tryb."
            )
        )
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.saveBtn)
        waitFor("ostrzeżenie o starszej wersji") { text(sc, R.id.settingsStatus).contains("zainstaluj wersję 3.2") }
        click(sc, R.id.closeBtn)
        click(sc, R.id.modeNewBtn)
        waitFor("komunikat o starszym odbiorniku") { text(sc, R.id.infoView).contains("Zainstaluj odbiornik w wersji 3.2") }
        assertFalse(visible(sc, R.id.newProdOverlay))
        sc.close()
    }

    // ------------------------------------------------------------------ wersja 3.3: lista na telefonie, przypisanie kodu, zerowanie

    private val pA = listOf("2", "5900000000017", "SOKOŁÓW PARÓWKI", "25", "szt.", "4.5", "5%", "123456", "")
    private val pB = listOf("3", "", "ŁUKÓW PARÓWKI EKSTRA", "3", "szt.", "6", "8%", "234567", "")
    private val pC = listOf("4", "", "BANANY", "1.5", "kg", "5.99", "5%", "345678", "owoce")

    private fun plist(from: Int, next: Int, vararg prods: List<String>): String =
        (listOf("OK", "PLIST", from.toString(), next.toString(), prods.size.toString()) + prods.flatMap { it }).joinToString("\t")

    /** Atrapa odbiornika 3.3 (protokół 6): PING, lista produktów w jednej porcji i odpowiedzi z `extra`. */
    private fun startPc6(
        list: String = plist(2, 0, pA, pB, pC),
        macro: Int = 2,
        extra: (String) -> String? = { null }
    ): MockPc {
        val mock = MockPc(5599) { line ->
            extra(line) ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM\tADD\t6\t0"
                "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t6\t$macro"
                "1234|LISTALL|2" -> list
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        return mock
    }

    private fun launchPolling(): ActivityScenario<MainActivity> {
        MainActivity.pollingEnabled = true
        return launch()
    }

    private fun countOf(mock: MockPc, line: String) = mock.received.count { it == line }

    @Test
    fun zh_szukanie_na_zywo_dziala_na_liscie_z_telefonu_bez_pytania_komputera() {
        val sel = "1234|SELECT|3\tŁUKÓW PARÓWKI EKSTRA"
        val mock = startPc6 { line -> if (line == sel) "OK\tFOUND\tADD\tŁUKÓW PARÓWKI EKSTRA\t3\tszt.\t6\t8%\t3\t" else null }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        assertEquals("Szukaj produktu", text(sc, R.id.searchTitle))
        assertTrue(visible(sc, R.id.searchFilterRow))
        // pisanie bez klikania SZUKAJ - wyniki same się pojawiają
        setText(sc, R.id.searchInput, "parowki")
        waitFor("wyniki na żywo") { childCount(sc, R.id.searchResults) == 2 }
        assertTrue(text(sc, R.id.searchStatus).contains("Znaleziono 2"))
        assertTrue(childText(sc, R.id.searchResults, 0).contains("PARÓWKI"))
        val texts = listOf(childText(sc, R.id.searchResults, 0), childText(sc, R.id.searchResults, 1))
        assertEquals("tylko produkt bez kodu ma znacznik", 1, texts.count { it.contains("BEZ KODU") })
        assertTrue(texts.first { it.contains("BEZ KODU") }.contains("ŁUKÓW"))
        shot("12_szukanie_na_zywo")
        // filtr "tylko bez kodu"
        click(sc, R.id.noCodeChip)
        waitFor("filtr bez kodu") { childCount(sc, R.id.searchResults) == 1 }
        assertTrue(childText(sc, R.id.searchResults, 0).contains("ŁUKÓW PARÓWKI EKSTRA"))
        // szukanie po końcówce kodu (filtr wyłączony)
        click(sc, R.id.noCodeChip)
        setText(sc, R.id.searchInput, "0017")
        waitFor("końcówka kodu") { childCount(sc, R.id.searchResults) == 1 && childText(sc, R.id.searchResults, 0).contains("SOKOŁÓW") }
        assertTrue(childText(sc, R.id.searchResults, 0).contains("5900000000017"))
        // wybór z listy: komputer dostaje numer wiersza i NAZWĘ do sprawdzenia
        setText(sc, R.id.searchInput, "lukow")
        waitFor("wynik dla nowego tekstu") { childCount(sc, R.id.searchResults) == 1 && childText(sc, R.id.searchResults, 0).contains("ŁUKÓW") }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("karta wybranego produktu") { text(sc, R.id.nameView) == "ŁUKÓW PARÓWKI EKSTRA" }
        assertFalse(visible(sc, R.id.searchOverlay))
        assertTrue(mock.received.contains(sel))
        assertFalse("szukanie nie pyta komputera", mock.received.any { it.contains("|SEARCH|") })
        sc.close()
    }

    @Test
    fun zi_lista_w_kilku_porcjach_zapisuje_sie_na_telefonie() {
        val mock = startPc6 { line ->
            when (line) {
                "1234|LISTALL|2" -> plist(2, 4, pA, pB)
                "1234|LISTALL|4" -> plist(4, 0, pC)
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("druga porcja") { mock.received.contains("1234|LISTALL|4") }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cache = java.io.File(ctx.filesDir, ProductSync.cacheFileName("127.0.0.1", 5599))
        waitFor("kopia listy na telefonie") { cache.isFile && ProductSync.load(cache).size == 3 }
        sc.close()

        // druga sesja: komputer nie odpowiada (nie ma serwera), a szukanie nadal działa na zapamiętanej liście
        mock.stop()
        pc = null
        MainActivity.pollingEnabled = false
        val sc2 = launch()
        click(sc2, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc2, R.id.searchOverlay) }
        setText(sc2, R.id.searchInput, "banany")
        waitFor("wynik z zapamiętanej listy") { childCount(sc2, R.id.searchResults) == 1 }
        assertTrue(childText(sc2, R.id.searchResults, 0).contains("BANANY"))
        sc2.close()
    }

    @Test
    fun zj_nieaktualna_lista_wybor_odrzucony_i_lista_odswiezona() {
        val mock = startPc6 { line ->
            if (line == "1234|SELECT|3\tŁUKÓW PARÓWKI EKSTRA") "OK\tSTALE\tProdukt w bazie zmienił się w międzyczasie. Odświeżam listę." else null
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "lukow")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        val before = countOf(mock, "1234|LISTALL|2")
        clickChild(sc, R.id.searchResults, 0)
        waitFor("komunikat o nieaktualnej liście") { text(sc, R.id.searchStatus).contains("zmienił się w międzyczasie") }
        assertTrue(visible(sc, R.id.searchOverlay))
        assertFalse("karta produktu się nie pokazała", visible(sc, R.id.cardGroup))
        waitFor("ponowne pobranie listy") { countOf(mock, "1234|LISTALL|2") > before }
        sc.close()
    }

    @Test
    fun zk_przypisanie_zeskanowanego_kodu_do_istniejacego_produktu() {
        val newCode = "5900000000109"
        val scans = java.util.concurrent.atomic.AtomicInteger(0)
        val assign = "1234|ASSIGNCODE|4\tBANANY\t$newCode"
        val mock = startPc6 { line ->
            when (line) {
                "1234|SCAN|$newCode" -> if (scans.getAndIncrement() == 0) "OK\tNOTFOUND\tADD" else "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%\t4\t$newCode"
                assign -> "OK\tASSIGNED\tPrzypisano kod $newCode do: BANANY"
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        sc.onActivity { it.onCode(newCode) }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        assertTrue(visible(sc, R.id.confirmBtn))
        assertTrue(visible(sc, R.id.editBtn))
        assertEquals("Przypisz do istniejącego produktu", text(sc, R.id.editBtn))
        shot("13_nieznany_kod_przypisz")
        click(sc, R.id.editBtn)
        waitFor("okno przypisania") { visible(sc, R.id.searchOverlay) }
        assertEquals("Przypisz kod do produktu", text(sc, R.id.searchTitle))
        assertTrue(text(sc, R.id.searchHint).contains(newCode))
        // domyślnie tylko produkty bez kodu (są 2: ŁUKÓW i BANANY)
        waitFor("lista produktów bez kodu") { childCount(sc, R.id.searchResults) == 2 }
        setText(sc, R.id.searchInput, "banany")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("okienko potwierdzenia") { var d = false; sc.onActivity { d = it.openDialog != null }; d }
        shot("14_przypisanie_potwierdzenie")
        assertFalse("bez potwierdzenia nic nie idzie do komputera", mock.received.any { it.contains("|ASSIGNCODE|") })
        sc.onActivity { it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
        waitFor("karta produktu po przypisaniu") { text(sc, R.id.nameView) == "BANANY" }
        assertTrue(mock.received.contains(assign))
        assertEquals("kod wysłany do skanowania drugi raz (po przypisaniu)", 2, countOf(mock, "1234|SCAN|$newCode"))
        assertFalse(visible(sc, R.id.searchOverlay))
        sc.close()
    }

    @Test
    fun zl_przypisanie_odrzucone_przez_komputer_zostaje_w_oknie_z_komunikatem() {
        val newCode = "5900000000017"
        val mock = startPc6 { line ->
            when (line) {
                "1234|SCAN|$newCode" -> "OK\tNOTFOUND\tADD"
                "1234|ASSIGNCODE|3\tŁUKÓW PARÓWKI EKSTRA\t$newCode" -> "ERR\tTen kod ma już inny produkt: SOKOŁÓW PARÓWKI."
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        sc.onActivity { it.onCode(newCode) }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.editBtn)
        waitFor("okno przypisania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "lukow")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("okienko potwierdzenia") { var d = false; sc.onActivity { d = it.openDialog != null }; d }
        sc.onActivity { it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
        waitFor("komunikat z komputera") { text(sc, R.id.searchStatus).contains("Ten kod ma już inny produkt") }
        assertTrue(visible(sc, R.id.searchOverlay))
        assertEquals("kod nie jest wysyłany do skanowania ponownie", 1, countOf(mock, "1234|SCAN|$newCode"))
        sc.close()
    }

    @Test
    fun zm_produkt_z_kodem_nie_da_sie_wybrac_do_przypisania() {
        val newCode = "5900000000109"
        val mock = startPc6 { line -> if (line == "1234|SCAN|$newCode") "OK\tNOTFOUND\tADD" else null }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        sc.onActivity { it.onCode(newCode) }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.editBtn)
        waitFor("okno przypisania") { visible(sc, R.id.searchOverlay) }
        click(sc, R.id.noCodeChip)                       // wyłączamy filtr: widać też produkty z kodem
        setText(sc, R.id.searchInput, "sokolow")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("komunikat") { text(sc, R.id.searchStatus).contains("ma już kod (5900000000017)") }
        assertFalse(mock.received.any { it.contains("|ASSIGNCODE|") })
        sc.onActivity { assertTrue(it.openDialog == null) }
        sc.close()
    }

    @Test
    fun zn_stary_odbiornik_nie_oferuje_przypisania_kodu() {
        startPc(mapOf("1234|SCAN|5900000000109" to "OK\tNOTFOUND\tADD"))
        setPrefs()
        val sc = launch()
        sc.onActivity { it.onCode("5900000000109") }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        assertTrue(visible(sc, R.id.confirmBtn))
        assertFalse(visible(sc, R.id.editBtn))
        sc.close()
    }

    @Test
    fun zo_zerowanie_stanow_z_potwierdzeniem() {
        val mock = startPc6 { line ->
            when (line) {
                "1234|ZEROINFO|" -> "OK\tZEROINFO\t7\t486.68"
                "1234|ZEROALL|7" -> "OK\tZEROED\tWyzerowano stany (7 produktów). Kopia: C:\\magazyn\\Kopie zapasowe\\Przed zerowaniem\\a.xlsm"
                else -> null
            }
        }
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.zeroBtn)
        waitFor("okienko potwierdzenia") { var d = false; sc.onActivity { d = it.openDialog != null }; d }
        assertTrue(mock.received.contains("1234|ZEROINFO|"))
        assertFalse("przed potwierdzeniem nic nie jest zerowane", mock.received.any { it.contains("|ZEROALL|") })
        shot("15_zerowanie_potwierdzenie")
        // Anuluj
        sc.onActivity { it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick() }
        waitFor("anulowano") { text(sc, R.id.settingsStatus).contains("Anulowano") }
        assertFalse(mock.received.any { it.contains("|ZEROALL|") })
        // jeszcze raz i potwierdzenie
        click(sc, R.id.zeroBtn)
        waitFor("okienko potwierdzenia 2") { var d = false; sc.onActivity { d = it.openDialog != null }; d }
        sc.onActivity { it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
        waitFor("wynik zerowania") { text(sc, R.id.settingsStatus).contains("Wyzerowano stany (7 produktów)") }
        assertEquals(1, countOf(mock, "1234|ZEROALL|7"))
        sc.close()
    }

    @Test
    fun zp_zerowanie_wymaga_nowego_pliku_i_nowego_odbiornika() {
        // makra z pliku v15 (wersja 1): nie pytamy nawet o stany
        val mock = startPc6(macro = 1)
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.zeroBtn)
        waitFor("komunikat o pliku v16") { text(sc, R.id.settingsStatus).contains("v16") }
        assertFalse(mock.received.any { it.contains("ZEROINFO") || it.contains("ZEROALL") })
        sc.close()
    }

    @Test
    fun zq_zerowanie_gdy_wszystkie_stany_sa_zerowe() {
        val mock = startPc6 { line -> if (line == "1234|ZEROINFO|") "OK\tZEROINFO\t0\t0.00" else null }
        setPrefs()
        val sc = launch()
        click(sc, R.id.settingsBtn)
        waitFor("nakładka ustawień") { visible(sc, R.id.settingsOverlay) }
        click(sc, R.id.zeroBtn)
        waitFor("komunikat") { text(sc, R.id.settingsStatus).contains("już zerowe") }
        sc.onActivity { assertTrue(it.openDialog == null) }
        assertFalse(mock.received.any { it.contains("|ZEROALL|") })
        sc.close()
    }

    // ------------------------------------------------------------------ wersja 3.3.1: stan zapisu pliku i przycisk "Zapisz teraz" (protokół 7)

    private fun startPc7(extra: (String) -> String? = { null }): MockPc {
        val mock = MockPc(5599) { line ->
            extra(line) ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM\tADD\t7\t0\t1\t14:32:05\t0"
                "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t7\t2\t1\t14:32:05\t0"
                "1234|LISTALL|2" -> plist(2, 0, pA, pB, pC)
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        return mock
    }

    @Test
    fun zr_niezapisane_operacje_i_przycisk_zapisz_teraz() {
        var saved = false
        val mock = startPc7 { line ->
            when (line) {
                "1234|PING|" ->
                    if (saved) "OK\tPING\tCOM\tADD\t7\t0\t1\t14:40:00\t0" else "OK\tPING\tCOM\tADD\t7\t0\t0\t14:32:05\t3"
                "1234|SAVE|" -> { saved = true; "OK\tSAVED\tZapisano o 14:40:00 (zapis trwał 1,8 s)" }
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("wiersz zapisu") { visible(sc, R.id.saveRow) }
        waitFor("niezapisane operacje") { text(sc, R.id.saveInfo).contains("NIEZAPISANE (3 oper.)") }
        assertTrue(text(sc, R.id.saveInfo).contains("ostatni zapis 14:32:05"))
        assertEquals(Color.parseColor("#FFB300"), textColor(sc, R.id.saveInfo))
        shot("16_niezapisane")
        click(sc, R.id.saveNowBtn)
        waitFor("zapis wykonany") { text(sc, R.id.saveInfo).contains("Zapisano o 14:40:00") }
        assertEquals(Color.parseColor("#66BB6A"), textColor(sc, R.id.saveInfo))
        assertEquals(1, countOf(mock, "1234|SAVE|"))
        shot("17_zapisano")
        sc.close()
    }

    @Test
    fun zs_zapisany_plik_pokazuje_godzine_zapisu() {
        startPc7()
        setPrefs()
        val sc = launchPolling()
        waitFor("wiersz zapisu") { visible(sc, R.id.saveRow) }
        waitFor("godzina zapisu") { text(sc, R.id.saveInfo) == "✔ Zapisano o 14:32:05" }
        sc.close()
    }

    @Test
    fun zt_blad_zapisu_pokazuje_komunikat() {
        startPc7 { line ->
            if (line == "1234|SAVE|") "ERR\tZapis nie powiodl sie (plik tylko do odczytu)." else null
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("wiersz zapisu") { visible(sc, R.id.saveRow) }
        click(sc, R.id.saveNowBtn)
        waitFor("karta z błędem") { text(sc, R.id.nameView) == "Nie zapisano pliku" }
        assertTrue(text(sc, R.id.infoView).contains("plik tylko do odczytu"))
        sc.close()
    }

    @Test
    fun zu_starszy_odbiornik_nie_ma_wiersza_zapisu() {
        val mock = startPc6()
        setPrefs()
        val sc = launchPolling()
        waitFor("odpytanie komputera") { mock.received.contains("1234|PING|") }
        Thread.sleep(600)
        assertFalse(visible(sc, R.id.saveRow))
        sc.close()
    }

    // ------------------------------------------------------------------ wersja 3.3.2: stan produktu poprawiany lokalnie po operacji

    @Test
    fun zv_ilosc_poprawia_stan_na_liscie_bez_ponownego_pobierania() {
        val sel = "1234|SELECT|4\tBANANY"
        val mock = startPc7 { line ->
            when (line) {
                sel -> "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%\t4\t"
                "1234|QTY|1" -> "OK\tDONE\tDodano 1 kg do: BANANY (było 1,5, jest 2,5)"
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "banany")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        assertTrue(childText(sc, R.id.searchResults, 0).contains("stan: 1,5 kg"))
        clickChild(sc, R.id.searchResults, 0)
        waitFor("karta wybranego produktu") { text(sc, R.id.nameView) == "BANANY" }
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie zapisu") { text(sc, R.id.modeChip) == "DODANO" }
        assertTrue(mock.received.contains("1234|QTY|1"))
        val loads = countOf(mock, "1234|LISTALL|2")
        waitFor("powrót do podglądu aparatu", 6000) { !visible(sc, R.id.cardGroup) && visible(sc, R.id.idleGroup) }
        // szukanie po operacji: lista pokazuje nowy stan i NIE jest pobierana od nowa
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "banany")
        waitFor("wynik z nowym stanem") { childCount(sc, R.id.searchResults) == 1 && childText(sc, R.id.searchResults, 0).contains("stan: 2,5 kg") }
        Thread.sleep(800)
        assertEquals("lista nie jest pobierana od nowa po zwykłej operacji", loads, countOf(mock, "1234|LISTALL|2"))
        // nowy stan jest też w pamięci telefonu
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cache = java.io.File(ctx.filesDir, ProductSync.cacheFileName("127.0.0.1", 5599))
        waitFor("kopia listy z nowym stanem") { ProductSync.load(cache).firstOrNull { it.row == 4 }?.stock == "2.5" }
        sc.close()
    }

    @Test
    fun zw_potwierdzenie_bez_nowego_stanu_odswieza_liste_przy_otwarciu_szukania() {
        val sel = "1234|SELECT|4\tBANANY"
        val mock = startPc7 { line ->
            when (line) {
                sel -> "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%\t4\t"
                "1234|QTY|1" -> "OK\tDONE\tIlość wpisana do Excela, ale nie udało się odczytać potwierdzenia. Sprawdź stan produktu na komputerze."
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        setText(sc, R.id.searchInput, "banany")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("karta wybranego produktu") { text(sc, R.id.nameView) == "BANANY" }
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie zapisu") { text(sc, R.id.modeChip) == "DODANO" }
        val loads = countOf(mock, "1234|LISTALL|2")
        waitFor("powrót do podglądu aparatu", 6000) { !visible(sc, R.id.cardGroup) && visible(sc, R.id.idleGroup) }
        click(sc, R.id.searchBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        waitFor("lista pobrana od nowa (nie znamy nowego stanu)") { countOf(mock, "1234|LISTALL|2") > loads }
        sc.close()
    }

    @Test
    fun zx_cofniecie_odswieza_liste_od_razu() {
        val mock = startPc7 { line ->
            when (line) {
                "1234|UNDOINFO|" -> "OK\tUNDOINFO\tDODANO 1 kg: BANANY. Stan teraz 2,5 kg, po cofnięciu 1,5 kg."
                "1234|UNDO|" -> "OK\tUNDONE\tCofnięto: DODANO 1 kg - BANANY"
                else -> null
            }
        }
        setPrefs()
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        Thread.sleep(500)
        val loads = countOf(mock, "1234|LISTALL|2")
        click(sc, R.id.undoBtn)
        waitFor("karta cofania") { text(sc, R.id.modeChip) == "COFNIJ OSTATNIĄ OPERACJĘ" }
        click(sc, R.id.confirmBtn)
        waitFor("potwierdzenie cofnięcia") { text(sc, R.id.modeChip) == "COFNIĘTO" }
        waitFor("lista pobrana od nowa po cofnięciu") { countOf(mock, "1234|LISTALL|2") > loads }
        sc.close()
    }

    // ------------------------------------------------------------------ wersja 4: karta z listy telefonu, zapis w tle, błędy zapisu

    private val bananyCode = "5900000000048"
    private val bananyRow = listOf("4", bananyCode, "BANANY", "1.5", "kg", "5.99", "5%", "345678", "owoce")
    private val bananyFound = "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%\t4\t$bananyCode"

    /** Stan pA na liście z komputera - zmieniany w testach, żeby sprawdzić "co się stało z zapisem". */
    @Volatile
    private var stockA = "25"

    private fun listWithStockA(): String {
        val a = listOf("2", "5900000000017", "SOKOŁÓW PARÓWKI", stockA, "szt.", "4.5", "5%", "123456", "")
        return plist(2, 0, a, pB, bananyRow)
    }

    /** Atrapa odbiornika 3.3.3 dla nowej aplikacji: lista z kodami, PING z protokołem 7, odpowiedzi z `extra`. */
    private fun startPc4(extra: (String) -> String? = { null }): MockPc {
        stockA = "25"
        val mock = MockPc(5599) { line ->
            extra(line) ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM\tADD\t7\t0\t1\t14:32:05\t0"
                "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t7\t2\t1\t14:32:05\t0"
                "1234|LISTALL|2" -> listWithStockA()
                "1234|SCAN|$code" -> foundReply
                "1234|SCAN|$bananyCode" -> bananyFound
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        return mock
    }

    /** Czeka, aż telefon ma listę produktów i wie, że komputer odpowiada - wtedy karta pokazuje się od razu. */
    private fun launchReady(mock: MockPc): ActivityScenario<MainActivity> {
        val sc = launchPolling()
        waitFor("pobranie listy") { mock.received.contains("1234|LISTALL|2") }
        waitFor("połączenie") { text(sc, R.id.statusChip) == "● Połączono" }
        Thread.sleep(500)
        return sc
    }

    private fun scanAndVerify(sc: ActivityScenario<MainActivity>, scanCode: String, name: String) {
        sc.onActivity { it.onCode(scanCode) }
        waitFor("karta $name") { text(sc, R.id.nameView) == name }
        waitFor("potwierdzenie z Excela") { !visible(sc, R.id.verifyView) }
    }

    @Test
    fun zza_karta_pokazuje_sie_od_razu_z_listy_a_excel_potwierdza_w_tle() {
        val mock = startPc4 { line -> if (line == "1234|SCAN|$code") { Thread.sleep(2000); foundReply } else null }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(code) }
        waitFor("karta z listy telefonu", 1500) { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        // odpowiedź komputera dopiero za ~2 s, a karta już jest
        assertTrue(visible(sc, R.id.verifyView))
        assertTrue(text(sc, R.id.verifyView).contains("Sprawdzam"))
        assertEquals("DODAWANIE", text(sc, R.id.modeChip))
        assertTrue(text(sc, R.id.infoView).contains("Stan: 25 szt."))
        shot("21_karta_od_razu")
        waitFor("potwierdzenie z Excela", 6000) { !visible(sc, R.id.verifyView) }
        click(sc, R.id.confirmBtn)
        waitFor("QTY wysłane") { mock.received.contains("1234|QTY|1") }
        assertTrue("SCAN musi być przed QTY", mock.received.indexOf("1234|SCAN|$code") < mock.received.indexOf("1234|QTY|1"))
        sc.close()
    }

    @Test
    fun zzb_zatwierdzenie_przed_odpowiedzia_komputera_czeka_na_potwierdzenie_produktu() {
        val mock = startPc4 { line ->
            when (line) {
                "1234|SCAN|$code" -> { Thread.sleep(1800); foundReply }
                "1234|QTY|1" -> doneReply
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(code) }
        waitFor("karta z listy telefonu", 1500) { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.confirmBtn)
        assertTrue(text(sc, R.id.verifyView).contains("Czekam na potwierdzenie"))
        assertFalse("ilość nie może pójść przed potwierdzeniem produktu", mock.received.any { it.contains("|QTY|") })
        waitFor("zapis po potwierdzeniu", 8000) { mock.received.contains("1234|QTY|1") }
        assertTrue(mock.received.indexOf("1234|SCAN|$code") < mock.received.indexOf("1234|QTY|1"))
        waitFor("wynik na liście operacji") { text(sc, R.id.recentView).contains("Dodano 2 szt.") }
        sc.close()
    }

    @Test
    fun zzc_gdy_komputer_wskazuje_inny_produkt_niz_lista_telefonu_nic_sie_nie_zapisuje() {
        val other = "OK\tFOUND\tADD\tŁUKÓW PARÓWKI EKSTRA\t3\tszt.\t6\t8%\t3\t$code"
        val mock = startPc4 { line ->
            when (line) {
                "1234|SCAN|$code" -> { Thread.sleep(1500); other }
                "1234|QTY|1" -> doneReply
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(code) }
        waitFor("karta z listy telefonu", 1500) { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.confirmBtn)   // zatwierdzone, zanim komputer odpowiedział
        waitFor("karta z danymi z Excela", 8000) { text(sc, R.id.nameView) == "ŁUKÓW PARÓWKI EKSTRA" }
        assertTrue(text(sc, R.id.verifyView).contains("nieaktualna"))
        assertTrue(visible(sc, R.id.qtyRow))
        Thread.sleep(700)
        assertFalse("nie wolno zapisać ilości przy innym produkcie", mock.received.any { it.contains("|QTY|") })
        assertTrue(text(sc, R.id.recentView).contains("Nie zapisano: SOKOŁÓW PARÓWKI"))
        shot("22_lista_nieaktualna")
        sc.close()
    }

    @Test
    fun zzd_gdy_excel_nie_zna_kodu_z_listy_telefonu_karta_zamienia_sie_na_nie_ma_w_bazie() {
        val mock = startPc4 { line -> if (line == "1234|SCAN|$code") "OK\tNOTFOUND\tADD" else null }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(code) }
        waitFor("karta nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        assertFalse(mock.received.any { it.contains("|QTY|") })
        sc.close()
    }

    @Test
    fun zze_brak_odpowiedzi_na_skan_zamienia_karte_na_blad_i_czysci_excela() {
        MainActivity.scanTimeoutMs = 800
        val mock = startPc4 { line -> if (line == "1234|SCAN|$code") { Thread.sleep(2000); foundReply } else null }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(code) }
        waitFor("karta z listy telefonu", 1500) { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        waitFor("błąd po braku odpowiedzi", 5000) { text(sc, R.id.modeChip) == "BŁĄD" }
        assertTrue(text(sc, R.id.nameView).contains(code))
        waitFor("CANCEL po błędzie", 8000) { countOf(mock, "1234|CANCEL|") >= 1 }
        assertFalse(mock.received.any { it.contains("|QTY|") })
        sc.close()
    }

    @Test
    fun zzf_zajety_excel_jest_ponawiany_i_zapis_sie_udaje() {
        MainActivity.qtyBusyDelayMs = 100
        var qtyCalls = 0
        val mock = startPc4 { line ->
            if (line == "1234|QTY|1") { qtyCalls++; if (qtyCalls <= 2) "BUSY\tEXCEL" else doneReply } else null
        }
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        click(sc, R.id.confirmBtn)
        waitFor("zapis po ponowieniach") { text(sc, R.id.recentView).contains("Dodano 2 szt.") }
        assertEquals(3, countOf(mock, "1234|QTY|1"))
        assertFalse(text(sc, R.id.modeChip) == "NIE ZAPISANO")
        sc.close()
    }

    @Test
    fun zzg_stale_zajety_excel_pokazuje_karte_bledu_a_ponowienie_ustawia_produkt_od_nowa() {
        MainActivity.qtyBusyRetries = 2
        MainActivity.qtyBusyDelayMs = 100
        var excelBusy = true
        val mock = startPc4 { line ->
            if (line == "1234|QTY|1") { if (excelBusy) "BUSY\tEXCEL" else doneReply } else null
        }
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        click(sc, R.id.confirmBtn)
        waitFor("karta błędu") { text(sc, R.id.modeChip) == "NIE ZAPISANO" }
        assertEquals("1 próba + 2 ponowienia", 3, countOf(mock, "1234|QTY|1"))
        assertTrue(text(sc, R.id.infoView).contains("Excel jest zajęty"))
        assertEquals("PONÓW ZAPIS", text(sc, R.id.confirmBtn))
        // użytkownik zamyka okno w Excelu i ponawia: CANCEL, nowy SCAN tego samego produktu, dopiero potem ilość
        excelBusy = false
        val before = mock.received.size
        click(sc, R.id.confirmBtn)
        waitFor("zapis po ponowieniu") { text(sc, R.id.recentView).contains("Dodano 2 szt.") }
        val after = mock.received.drop(before)
        val iScan = after.indexOf("1234|SCAN|$code")
        val iQty = after.indexOf("1234|QTY|1")
        assertTrue(after.toString(), iScan >= 0 && iQty > iScan)
        assertTrue(after.toString(), after.indexOf("1234|CANCEL|") in 0 until iScan)
        assertFalse(visible(sc, R.id.cardGroup) && text(sc, R.id.modeChip) == "NIE ZAPISANO")
        sc.close()
    }

    @Test
    fun zzh_brak_odpowiedzi_na_ilosc_nie_wiadomo_czy_zapisano_i_sprawdzenie_stanu_potwierdza_zapis() {
        MainActivity.qtyTimeoutMs = 800
        val mock = startPc4 { line -> if (line == "1234|QTY|1") { Thread.sleep(1500); doneReply } else null }
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        click(sc, R.id.confirmBtn)
        waitFor("karta wątpliwości", 6000) { text(sc, R.id.modeChip) == "NIE WIEM, CZY ZAPISANO" }
        assertEquals("SPRAWDŹ STAN W EXCELU", text(sc, R.id.confirmBtn))
        assertTrue(text(sc, R.id.infoView).contains("Nie wiadomo, czy ilość trafiła do Excela"))
        assertEquals("bez ślepego ponawiania", 1, countOf(mock, "1234|QTY|1"))
        shot("23_nie_wiem_czy_zapisano")
        stockA = "26"   // Excel miał czas zapisać: 25 + 1
        click(sc, R.id.confirmBtn)
        waitFor("wynik sprawdzenia", 8000) { text(sc, R.id.recentView).contains("po sprawdzeniu stanu") }
        assertTrue(text(sc, R.id.recentView).contains("26 szt."))
        waitFor("karta zamknięta") { !visible(sc, R.id.cardGroup) }
        assertEquals("ilość nie została wysłana drugi raz", 1, countOf(mock, "1234|QTY|1"))
        sc.close()
    }

    @Test
    fun zzi_sprawdzenie_stanu_gdy_nic_sie_nie_zapisalo_pozwala_ponowic() {
        MainActivity.qtyTimeoutMs = 800
        val mock = startPc4 { line -> if (line == "1234|QTY|1") { Thread.sleep(1500); doneReply } else null }
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        click(sc, R.id.confirmBtn)
        waitFor("karta wątpliwości", 6000) { text(sc, R.id.modeChip) == "NIE WIEM, CZY ZAPISANO" }
        click(sc, R.id.confirmBtn)    // stan nadal 25
        waitFor("stwierdzenie, że nie zapisano", 8000) { text(sc, R.id.modeChip) == "NIE ZAPISANO" }
        assertTrue(text(sc, R.id.infoView).contains("nadal 25"))
        assertEquals("PONÓW ZAPIS", text(sc, R.id.confirmBtn))
        sc.close()
    }

    @Test
    fun zzj_sprawdzenie_stanu_gdy_stan_jest_inny_niz_oczekiwany_nie_pozwala_ponawiac() {
        MainActivity.qtyTimeoutMs = 800
        val mock = startPc4 { line -> if (line == "1234|QTY|1") { Thread.sleep(1500); doneReply } else null }
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        click(sc, R.id.confirmBtn)
        waitFor("karta wątpliwości", 6000) { text(sc, R.id.modeChip) == "NIE WIEM, CZY ZAPISANO" }
        stockA = "40"    // ktoś zmienił stan inaczej: ani 25, ani 26
        click(sc, R.id.confirmBtn)
        waitFor("stan inny niż oczekiwany", 8000) { text(sc, R.id.infoView).contains("powinno być 26") }
        assertEquals("ROZUMIEM", text(sc, R.id.confirmBtn))
        sc.close()
    }

    @Test
    fun zzk_szybkie_ilosci_ustawiaja_pole_dla_sztuk_i_dla_kilogramow() {
        val mock = startPc4()
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        assertTrue(visible(sc, R.id.quickRow))
        assertEquals(7, childCount(sc, R.id.quickRow))
        clickChipWithText(sc, R.id.quickRow, "10")
        assertEquals("10", text(sc, R.id.qtyInput))
        shot("24_szybkie_ilosci")
        click(sc, R.id.cancelBtn)
        waitFor("ukrycie karty") { !visible(sc, R.id.cardGroup) }
        // kilogramy: inne przyciski, w tym pół kilograma
        Thread.sleep(1000)   // odstęp między skanami
        scanAndVerify(sc, bananyCode, "BANANY")
        assertEquals(5, childCount(sc, R.id.quickRow))
        clickChipWithText(sc, R.id.quickRow, "0,5")
        assertEquals("0,5", text(sc, R.id.qtyInput))
        sc.close()
    }

    @Test
    fun zzl_anulowanie_karty_z_listy_telefonu_wysyla_cancel_po_skanie() {
        val mock = startPc4 { line -> if (line == "1234|SCAN|$code") { Thread.sleep(1200); foundReply } else null }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(code) }
        waitFor("karta z listy telefonu", 1500) { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        click(sc, R.id.cancelBtn)
        waitFor("ukrycie karty") { !visible(sc, R.id.cardGroup) }
        waitFor("CANCEL po SCAN", 6000) { mock.received.contains("1234|CANCEL|") }
        assertTrue(mock.received.indexOf("1234|SCAN|$code") < mock.received.indexOf("1234|CANCEL|"))
        assertFalse(mock.received.any { it.contains("|QTY|") })
        // po anulowaniu karta nie wraca, gdy spóźniona odpowiedź SCAN przyjdzie
        Thread.sleep(1500)
        assertFalse(visible(sc, R.id.cardGroup))
        sc.close()
    }

    @Test
    fun zzm_kolejny_produkt_mozna_skanowac_gdy_poprzedni_zapis_trwa_w_tle() {
        val mock = startPc4 { line ->
            when (line) {
                "1234|QTY|1" -> { Thread.sleep(1500); doneReply }
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady(mock)
        scanAndVerify(sc, code, "SOKOŁÓW PARÓWKI")
        click(sc, R.id.confirmBtn)
        // zapis trwa ~1,5 s, a kamera jest już wolna na kolejny produkt
        waitFor("wolny ekran po zatwierdzeniu", 1000) { !visible(sc, R.id.cardGroup) }
        assertTrue(text(sc, R.id.recentView).contains("zapisuję"))
        Thread.sleep(1000)   // odstęp między skanami
        sc.onActivity { it.onCode(bananyCode) }
        waitFor("karta kolejnego produktu", 1500) { text(sc, R.id.nameView) == "BANANY" }
        // zapis pierwszego dokończył się w tle i jest w dzienniku, a karta bananów nie została zasłonięta
        waitFor("wynik pierwszego zapisu", 6000) { text(sc, R.id.recentView).contains("Dodano 2 szt.") }
        assertEquals("BANANY", text(sc, R.id.nameView))
        // kolejność poleceń: SCAN, QTY, dopiero potem SCAN następnego produktu
        val r = mock.received
        assertTrue(r.toString(), r.indexOf("1234|QTY|1") < r.indexOf("1234|SCAN|$bananyCode"))
        shot("25_zapis_w_tle")
        sc.close()
    }

    // ------------------------------------------------------------------ wersja 4.1: kilka kodów kreskowych na produkt (protokół 8)

    private val altCode1 = "5900000000101"
    private val altCode2 = "5900000000102"
    private val altBananas = "2000000000015"
    private val pA8 = pA + "$altCode1;$altCode2"
    private val pB8 = pB + ""
    private val pC8 = listOf("4", "", "BANANY", "1.5", "kg", "5.99", "5%", "345678", "owoce", altBananas)

    /** Atrapa odbiornika 3.4 (protokół 8): lista z kodami dodatkowymi (10. pole) na żądanie "2<TAB>8". */
    private fun startPc8(extra: (String) -> String? = { null }): MockPc {
        val mock = MockPc(5599) { line ->
            extra(line) ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM\tADD\t8\t3\t1\t14:32:05\t0"
                "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t8\t3\t1\t14:32:05\t0"
                "1234|LISTALL|2\t8" -> plist(2, 0, pA8, pB8, pC8)
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        return mock
    }

    private fun launchReady8(mock: MockPc): ActivityScenario<MainActivity> {
        val sc = launchPolling()
        waitFor("pobranie listy z kodami dodatkowymi") { mock.received.contains("1234|LISTALL|2\t8") }
        waitFor("połączenie") { text(sc, R.id.statusChip) == "● Połączono" }
        Thread.sleep(500)
        return sc
    }

    @Test
    fun zzn_kod_dodatkowy_pokazuje_karte_od_razu_z_listy_telefonu() {
        val mock = startPc8 { line ->
            if (line == "1234|SCAN|$altCode2") { Thread.sleep(2000); foundReply } else null
        }
        setPrefs()
        val sc = launchReady8(mock)
        assertFalse("odbiornik 3.4 dostaje prośbę o kody dodatkowe", mock.received.contains("1234|LISTALL|2"))
        sc.onActivity { it.onCode(altCode2) }
        // komputer odpowiada dopiero za ~2 s, a karta (z kodu dodatkowego) już jest
        waitFor("karta z listy telefonu", 1500) { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        assertTrue(visible(sc, R.id.verifyView))
        waitFor("potwierdzenie z Excela", 6000) { !visible(sc, R.id.verifyView) }
        sc.close()
    }

    @Test
    fun zzo_produkt_tylko_z_kodem_dodatkowym_jest_znajdowany_i_zapisywany() {
        val bananasFound = "OK\tFOUND\tADD\tBANANY\t1.5\tkg\t5.99\t5%\t4\t"      // kolumna C pusta
        val mock = startPc8 { line ->
            when (line) {
                "1234|SCAN|$altBananas" -> bananasFound
                "1234|QTY|1" -> "OK\tDONE\tDodano 1 kg do: BANANY (było 1.5, jest 2.5)"
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady8(mock)
        scanAndVerify(sc, altBananas, "BANANY")
        click(sc, R.id.confirmBtn)
        waitFor("zapis") { text(sc, R.id.recentView).contains("Dodano 1 kg") }
        assertTrue(mock.received.indexOf("1234|SCAN|$altBananas") < mock.received.indexOf("1234|QTY|1"))
        sc.close()
    }

    @Test
    fun zzp_nieznany_kod_mozna_dopisac_jako_dodatkowy_do_produktu_ktory_juz_ma_kod() {
        val newCode = "5900000000999"
        val scans = java.util.concurrent.atomic.AtomicInteger(0)
        val assign = "1234|ASSIGNCODE|2\tSOKOŁÓW PARÓWKI\t$newCode"
        val mock = startPc8 { line ->
            when (line) {
                "1234|SCAN|$newCode" -> if (scans.getAndIncrement() == 0) "OK\tNOTFOUND\tADD" else foundReply
                assign -> "OK\tASSIGNED\tDodano kod dodatkowy $newCode do: SOKOŁÓW PARÓWKI"
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady8(mock)
        sc.onActivity { it.onCode(newCode) }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.editBtn)
        waitFor("okno przypisania") { visible(sc, R.id.searchOverlay) }
        assertTrue(text(sc, R.id.searchHint).contains("dopisany jako dodatkowy"))
        // odbiornik 3.4: lista nie jest zawężona do produktów bez kodu
        setText(sc, R.id.searchInput, "sokolow")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        val row = childText(sc, R.id.searchResults, 0)
        assertTrue(row, row.contains("kod: 5900000000017"))
        assertTrue(row, row.contains("dodatkowe: $altCode1, $altCode2"))
        shot("26_dopisanie_kodu_dodatkowego")
        clickChild(sc, R.id.searchResults, 0)
        waitFor("okienko potwierdzenia") { var d = false; sc.onActivity { d = it.openDialog != null }; d }
        var positive = ""
        sc.onActivity { positive = it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).text.toString() }
        assertEquals("DOPISZ KOD", positive)
        assertFalse("bez potwierdzenia nic nie idzie do komputera", mock.received.any { it.contains("|ASSIGNCODE|") })
        sc.onActivity { it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
        waitFor("karta produktu po dopisaniu kodu") { text(sc, R.id.nameView) == "SOKOŁÓW PARÓWKI" }
        assertTrue(mock.received.contains(assign))
        assertEquals("kod wysłany do skanowania drugi raz (po dopisaniu)", 2, countOf(mock, "1234|SCAN|$newCode"))
        assertFalse(visible(sc, R.id.searchOverlay))
        sc.close()
    }

    @Test
    fun zzq_odbiornik_sprzed_3_4_nie_dopisuje_kodu_do_produktu_z_kodem() {
        // protokół 7 (odbiornik 3.3.3): lista bez kodów dodatkowych, a produkt z kodem nie da się wybrać do przypisania
        val newCode = "5900000000109"
        val mock = startPc4 { line -> if (line == "1234|SCAN|$newCode") "OK\tNOTFOUND\tADD" else null }
        setPrefs()
        val sc = launchReady(mock)
        assertFalse("stary odbiornik nie dostaje prośby o kody dodatkowe", mock.received.any { it.startsWith("1234|LISTALL|2\t") })
        sc.onActivity { it.onCode(newCode) }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.editBtn)
        waitFor("okno przypisania") { visible(sc, R.id.searchOverlay) }
        click(sc, R.id.noCodeChip)
        setText(sc, R.id.searchInput, "sokolow")
        waitFor("wynik") { childCount(sc, R.id.searchResults) == 1 }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("komunikat") { text(sc, R.id.searchStatus).contains("ma już kod (5900000000017)") }
        assertTrue(text(sc, R.id.searchStatus).contains("odbiornika 3.4"))
        assertFalse(mock.received.any { it.contains("|ASSIGNCODE|") })
        sc.close()
    }
}
