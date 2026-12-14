package pl.magazyn.skaner

import android.Manifest
import android.content.Context
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rules.GrantPermissionRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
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

@RunWith(AndroidJUnit4::class)
class FlowTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private var pc: MockPc? = null

    private val code = "5900000000017"
    private val foundReply = "OK\tFOUND\tADD\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%"
    private val doneReply = "OK\tDONE\tDodano 2 szt. do: SOKOŁÓW PARÓWKI (było 25, jest 27)"

    @After
    fun tearDown() {
        pc?.stop()
    }

    private fun startPc(overrides: Map<String, String> = emptyMap()): MockPc {
        val mock = MockPc(5599) { line ->
            overrides[line] ?: when (line) {
                "1234|PING|" -> "OK\tPING\tCOM"
                "1234|SCAN|$code" -> foundReply
                "1234|SCAN|5900000000099" -> "OK\tNOTFOUND\tADD"
                "1234|SCAN|5900000000031" -> "BUSY\tWAITING"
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
        assertTrue(pc!!.received.contains("1234|PING|"))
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
}
