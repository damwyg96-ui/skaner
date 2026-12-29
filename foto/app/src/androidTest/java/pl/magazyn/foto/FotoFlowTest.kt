package pl.magazyn.foto

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.ParcelFileDescriptor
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Atrapa odbiornika na komputerze: odpowiada tak, jak prawdziwy odbiornik (ten sam protokół co w Skanerze 4). */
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

    /** Polecenia bez PING (PING idzie w tle co kilka sekund i nie jest tu ważny). */
    fun commands(): List<String> = received.filter { !it.contains("|PING|") }

    fun stop() {
        running = false
        runCatching { server.close() }
    }
}

@RunWith(AndroidJUnit4::class)
class FotoFlowTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private var pc: MockPc? = null
    private val port = 5911

    private val kamis = Product(34, "5900084266345", "KAMIS CURRY 20G", "12", "szt.", "1.99", "23%")
    private val gulasz = Product(35, "", "KAMIS PRZYPR.DO GULASZU 25G", "4", "szt.", "2.1", "23%")
    private val mleko = Product(36, "5900000000017", "MLEKO 3,2% BUTELKA 1L", "30", "szt.", "3.1", "5%")
    private val list = listOf(kamis, gulasz, mleko)

    @Before
    fun setUp() {
        MainActivity.cameraEnabled = false
        clearData()
    }

    @After
    fun tearDown() {
        pc?.stop()
        MainActivity.cameraEnabled = true
        MainActivity.qtyTimeoutMs = 20000
        clearData()
    }

    private fun clearData() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("foto", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("produkty_") }?.forEach { it.delete() }
    }

    // ---------------------------------------------------------------- atrapa komputera

    private fun chunk(products: List<Product>): String =
        "OK\tPLIST\t2\t0\t${products.size}" + products.joinToString("") {
            "\t${it.row}\t${it.code}\t${it.name}\t${it.stock}\t${it.unit}\t${it.price}\t${it.vat}\t\t\t"
        }

    private fun startPc(extra: (String) -> String? = { null }): MockPc {
        val m = MockPc(port) { line ->
            val cmd = line.split("|", limit = 3).getOrNull(1) ?: ""
            extra(line) ?: when (cmd) {
                "PING" -> "OK\tPING\tCOM\tADD\t8\tx\t1\t12:00\t0"
                "LISTALL" -> chunk(list)
                "SELECT" -> "OK\tFOUND\tADD\tKAMIS CURRY 20G\t12\tszt.\t1.99\t23%\t34"
                "QTY" -> "OK\tDONE\tDodano 3 szt. do: KAMIS CURRY 20G (było 12, jest 15)"
                "CANCEL" -> "OK\tCANCELLED"
                "GETPROD" -> "OK\tPRODUCT\t34\t5900084266345\tKAMIS CURRY 20G\t12\tszt.\t1.99\t23%"
                "EDITPROD" -> "OK\tEDITED\tZmieniono: cena"
                else -> "ERR\tNieznane polecenie"
            }
        }
        pc = m
        return m
    }

    // ---------------------------------------------------------------- narzędzia

    private fun launch(): ActivityScenario<MainActivity> = ActivityScenario.launch(MainActivity::class.java)

    private fun <T> ui(sc: ActivityScenario<MainActivity>, f: (MainActivity) -> T): T {
        val ref = AtomicReference<T>()
        val latch = CountDownLatch(1)
        sc.onActivity {
            ref.set(f(it))
            latch.countDown()
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun allViews(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) allViews(v.getChildAt(i), out)
        return out
    }

    private fun byDesc(sc: ActivityScenario<MainActivity>, desc: String): View? =
        ui(sc) { a -> allViews(a.window.decorView).firstOrNull { it.isShown && it.contentDescription?.toString() == desc } }

    private fun click(sc: ActivityScenario<MainActivity>, desc: String) {
        ui(sc) { a ->
            val v = allViews(a.window.decorView).firstOrNull { it.isShown && it.contentDescription?.toString() == desc }
            assertNotNull("brak widoku: $desc", v)
            assertTrue("widok nieaktywny: $desc", v!!.isEnabled)
            v.performClick()
        }
    }

    private fun setText(sc: ActivityScenario<MainActivity>, desc: String, text: String) {
        ui(sc) { a ->
            val v = allViews(a.window.decorView).firstOrNull { it.isShown && it.contentDescription?.toString() == desc } as EditText?
            assertNotNull("brak pola: $desc", v)
            v!!.setText(text)
        }
    }

    /** Teksty wszystkich widocznych TextView (bez przycisków i pól wpisywania nie da się odróżnić, więc bierzemy wszystkie). */
    private fun texts(sc: ActivityScenario<MainActivity>): List<String> =
        ui(sc) { a -> allViews(a.window.decorView).filter { it is TextView && it.isShown }.map { (it as TextView).text.toString() } }

    private fun hasText(sc: ActivityScenario<MainActivity>, part: String): Boolean = texts(sc).any { it.contains(part) }

    private fun waitFor(desc: String, timeoutMs: Long = 10000, cond: () -> Boolean) {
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

    private fun lines(vararg l: Pair<String, Float>): List<OcrLine> = l.map { OcrLine(it.first, it.second) }

    /** Uruchamia aplikację z listą produktów i (opcjonalnie) połączeniem z atrapą komputera. */
    private fun launchReady(connect: Boolean): ActivityScenario<MainActivity> {
        val sc = launch()
        ui(sc) { it.testSetList(list) }
        if (connect) {
            ui(sc) { it.testConfigure("127.0.0.1", port, "1234") }
            waitFor("połączenie z atrapą komputera") { ui(sc) { it.testStatus() }.contains("połączono") }
        }
        return sc
    }

    private fun resultNames(sc: ActivityScenario<MainActivity>): List<String> =
        ui(sc) { a -> allViews(a.window.decorView).filter { it.isShown && it.contentDescription?.toString()?.startsWith("wynik ") == true }.map { it.contentDescription.toString().removePrefix("wynik ") } }

    // ---------------------------------------------------------------- testy

    @Test
    fun a_napisy_z_aparatu_daja_propozycje() {
        val sc = launchReady(false)
        ui(sc) { it.onOcrLines(lines("Kamis" to 60f, "Przyprawa do gulaszu" to 50f, "25 g" to 30f, "Skład: papryka, sól, cebula, czosnek" to 9f)) }
        waitFor("propozycje") { resultNames(sc).isNotEmpty() }
        assertEquals("KAMIS PRZYPR.DO GULASZU 25G", resultNames(sc).first())
        shot("01_propozycje_z_napisow")
        sc.close()
    }

    @Test
    fun b_reczne_szukanie_dziala_obok_aparatu() {
        val sc = launchReady(false)
        setText(sc, "szukaj", "mleko")
        waitFor("wyniki ręcznego szukania") { resultNames(sc).contains("MLEKO 3,2% BUTELKA 1L") }
        assertEquals(1, resultNames(sc).size)
        setText(sc, "szukaj", "5900084266345")
        waitFor("wynik po kodzie") { resultNames(sc) == listOf("KAMIS CURRY 20G") }
        sc.close()
    }

    @Test
    fun c_dodanie_ilosci_wysyla_select_i_qty() {
        val mock = startPc()
        val sc = launchReady(true)
        ui(sc) { it.onOcrLines(lines("Kamis" to 60f, "Curry" to 60f, "20 g" to 30f)) }
        waitFor("propozycja") { resultNames(sc).firstOrNull() == "KAMIS CURRY 20G" }
        click(sc, "wynik KAMIS CURRY 20G")
        waitFor("karta produktu") { byDesc(sc, "dodaj ilość") != null }
        shot("02_karta_produktu")
        click(sc, "dodaj ilość")
        waitFor("panel dodawania") { hasText(sc, "DODAWANIE") }
        assertTrue(hasText(sc, "Stan w Excelu teraz: 12 szt."))
        setText(sc, "ilość", "3")
        shot("03_dodawanie_ilosci")
        click(sc, "dodaj")
        waitFor("potwierdzenie") { hasText(sc, "DODANO") }
        assertTrue(hasText(sc, "było 12, jest 15"))
        shot("04_dodano")
        val cmds = mock.commands()
        assertTrue(cmds.toString(), cmds.contains("1234|SELECT|34\tKAMIS CURRY 20G"))
        assertEquals(1, cmds.count { it.contains("|QTY|") })
        assertTrue(cmds.contains("1234|QTY|3"))
        // stan na liście telefonu poprawiony bez pobierania listy od nowa
        waitFor("panel zamknięty", 12000) { !hasText(sc, "DODANO") }
        setText(sc, "szukaj", "curry")
        waitFor("stan 15 na liście") { hasText(sc, "Stan: 15 szt.") }
        sc.close()
    }

    @Test
    fun d_arkusz_usuwanie_blokuje_dodawanie() {
        val mock = startPc { line ->
            if (line.contains("|SELECT|")) "OK\tFOUND\tREMOVE\tKAMIS CURRY 20G\t12\tszt.\t1.99\t23%\t34" else null
        }
        val sc = launchReady(true)
        ui(sc) { it.onOcrLines(lines("Kamis" to 60f, "Curry" to 60f)) }
        waitFor("propozycja") { resultNames(sc).isNotEmpty() }
        click(sc, "wynik KAMIS CURRY 20G")
        waitFor("karta") { byDesc(sc, "dodaj ilość") != null }
        click(sc, "dodaj ilość")
        waitFor("komunikat o arkuszu") { hasText(sc, "arkuszu USUWANIE") }
        shot("05_arkusz_usuwanie")
        Thread.sleep(500)
        val cmds = mock.commands()
        assertEquals(0, cmds.count { it.contains("|QTY|") })
        assertTrue("po SELECT musi pójść CANCEL: $cmds", cmds.any { it.contains("|CANCEL|") })
        sc.close()
    }

    @Test
    fun e_niepewny_zapis_nie_jest_ponawiany_i_stan_jest_sprawdzany() {
        var stockNow = "12"
        val mock = startPc { line ->
            when {
                line.contains("|QTY|") -> "ERR\tNie mogę potwierdzić zapisu ilości. Sprawdź stan produktu w Excelu, zanim powtórzysz operację."     // komputer nie potwierdził zapisu: nie wiadomo, czy ilość trafiła do Excela
                line.contains("|GETPROD|") -> "OK\tPRODUCT\t34\t5900084266345\tKAMIS CURRY 20G\t$stockNow\tszt.\t1.99\t23%"
                else -> null
            }
        }
        val sc = launchReady(true)
        ui(sc) { it.onOcrLines(lines("Kamis" to 60f, "Curry" to 60f)) }
        waitFor("propozycja") { resultNames(sc).isNotEmpty() }
        click(sc, "wynik KAMIS CURRY 20G")
        waitFor("karta") { byDesc(sc, "dodaj ilość") != null }
        click(sc, "dodaj ilość")
        waitFor("panel dodawania") { hasText(sc, "DODAWANIE") }
        setText(sc, "ilość", "3")
        click(sc, "dodaj")
        waitFor("komunikat o niepewnym zapisie") { hasText(sc, "NIE WIEM, CZY ZAPISANO") }
        shot("06_nie_wiem_czy_zapisano")
        assertEquals("zapis nie może być ponowiony na ślepo", 1, mock.commands().count { it.contains("|QTY|") })
        // w Excelu ilość jednak jest (12 + 3): sprawdzenie stanu to rozpoznaje i nie każe zapisywać drugi raz
        stockNow = "15"
        click(sc, "SPRAWDŹ STAN W EXCELU")
        waitFor("wynik sprawdzenia") { hasText(sc, "ilość trafiła do Excela") }
        assertTrue(hasText(sc, "Stan teraz: 15 szt."))
        assertEquals(1, mock.commands().count { it.contains("|QTY|") })
        sc.close()
    }

    @Test
    fun f_niepewny_zapis_gdy_stan_sie_nie_zmienil_pozwala_zaczac_od_nowa() {
        startPc { line -> if (line.contains("|QTY|")) "ERR\tNie mogę potwierdzić zapisu ilości. Sprawdź stan produktu w Excelu, zanim powtórzysz operację." else null }
        val sc = launchReady(true)
        setText(sc, "szukaj", "curry")
        waitFor("wynik") { resultNames(sc).isNotEmpty() }
        click(sc, "wynik KAMIS CURRY 20G")
        waitFor("karta") { byDesc(sc, "dodaj ilość") != null }
        click(sc, "dodaj ilość")
        waitFor("panel") { hasText(sc, "DODAWANIE") }
        click(sc, "dodaj")
        waitFor("niepewny zapis") { hasText(sc, "NIE WIEM, CZY ZAPISANO") }
        click(sc, "SPRAWDŹ STAN W EXCELU")
        waitFor("stan bez zmian") { hasText(sc, "NIE została zapisana") }
        assertTrue(byDesc(sc, "SPRÓBUJ OD NOWA") != null)
        sc.close()
    }

    @Test
    fun g_edycja_produktu_wysyla_editprod_z_ta_sama_kolejnoscia_pol() {
        val mock = startPc()
        val sc = launchReady(true)
        setText(sc, "szukaj", "curry")
        waitFor("wynik") { resultNames(sc).isNotEmpty() }
        click(sc, "wynik KAMIS CURRY 20G")
        waitFor("karta") { byDesc(sc, "edytuj produkt") != null }
        click(sc, "edytuj produkt")
        waitFor("formularz edycji") { hasText(sc, "EDYTUJ PRODUKT") && byDesc(sc, "cena") != null }
        shot("07_edycja")
        setText(sc, "cena", "2,49")
        click(sc, "zapisz zmiany")
        waitFor("potwierdzenie edycji") { hasText(sc, "Zmieniono: cena") }
        val edit = mock.commands().first { it.contains("|EDITPROD|") }
        assertEquals("1234|EDITPROD|34\tKAMIS CURRY 20G\t5900084266345\tKAMIS CURRY 20G\t12\tszt.\t23\t2.49", edit)
        sc.close()
    }

    @Test
    fun h_lista_nieaktualna_odswieza_liste_z_komputera() {
        val mock = startPc { line -> if (line.contains("|SELECT|")) "OK\tSTALE\tProdukt w bazie zmienił się w międzyczasie." else null }
        val sc = launchReady(true)
        setText(sc, "szukaj", "curry")
        waitFor("wynik") { resultNames(sc).isNotEmpty() }
        click(sc, "wynik KAMIS CURRY 20G")
        waitFor("karta") { byDesc(sc, "dodaj ilość") != null }
        click(sc, "dodaj ilość")
        waitFor("komunikat") { hasText(sc, "LISTA NIEAKTUALNA") }
        waitFor("pobranie listy") { mock.commands().any { it.contains("|LISTALL|") } }
        assertEquals(0, mock.commands().count { it.contains("|QTY|") })
        sc.close()
    }

    @Test
    fun i_pobranie_listy_z_komputera_przez_ustawienia() {
        val mock = startPc()
        val sc = launch()
        click(sc, "ustawienia")
        waitFor("ustawienia") { byDesc(sc, "adres ip") != null }
        setText(sc, "adres ip", "127.0.0.1")
        setText(sc, "port", port.toString())
        setText(sc, "pin", "1234")
        click(sc, "pobierz listę")
        waitFor("lista pobrana") { hasText(sc, "Lista: 3 produktów") }
        assertTrue(ui(sc) { it.testStatus() }.contains("lista: 3"))
        shot("08_ustawienia")
        assertTrue(mock.commands().any { it == "1234|LISTALL|2\t8" })
        sc.close()
    }

    @Test
    fun j_import_csv_wczytuje_liste() {
        val sc = launch()
        val csv = "Lp.;Nazwa produktu;Kod produktu;Ilość;j.m;Kategoria VAT;Cena;Cena całościowa;Symbol dostawcy;Szukaj także jako;Kody dodatkowe\r\n" +
            "1;KAMIS CURRY 20G;5900084266345;12;szt.;23%;1,99;23,88;;;\r\n" +
            "2;MLEKO 3,2% BUTELKA 1L;;30;szt.;5%;3,10;93,00;;;5900000000017\r\n"
        ui(sc) { it.importCsvBytes(csv.toByteArray(Charsets.UTF_8), "baza.csv") }
        waitFor("status z listą") { ui(sc) { it.testStatus() }.contains("lista: 2") }
        setText(sc, "szukaj", "5900000000017")
        waitFor("wynik po kodzie dodatkowym") { resultNames(sc) == listOf("MLEKO 3,2% BUTELKA 1L") }
        sc.close()
    }

    @Test
    fun k_ocr_czyta_prawdziwy_obraz_z_napisami() {
        val bmp = Bitmap.createBitmap(1080, 700, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.BLACK
        p.isFakeBoldText = true
        p.textSize = 150f
        c.drawText("KAMIS", 60f, 190f, p)
        p.textSize = 120f
        c.drawText("CURRY", 60f, 360f, p)
        p.isFakeBoldText = false
        p.textSize = 70f
        c.drawText("20 g", 60f, 480f, p)
        p.textSize = 22f
        c.drawText("Skład: kurkuma, kolendra, pieprz, papryka, czosnek, imbir", 60f, 620f, p)
        val got = AtomicReference<List<OcrLine>?>()
        val latch = CountDownLatch(1)
        OcrAnalyzer.recognize(bmp) { got.set(it); latch.countDown() }
        assertTrue("ML Kit nie odpowiedział w 60 s", latch.await(60, TimeUnit.SECONDS))
        val l = got.get()
        assertNotNull("ML Kit zwrócił błąd", l)
        val joined = l!!.joinToString(" | ") { it.text + "@" + it.height }
        println("OCR: $joined")
        val all = l.joinToString(" ") { it.text.lowercase() }
        assertTrue("brak KAMIS w: $joined", all.contains("kamis"))
        assertTrue("brak CURRY w: $joined", all.contains("curry"))
        // największe napisy mają większą wysokość niż drobny druk
        val kamisH = l.first { it.text.lowercase().contains("kamis") }.height
        val smallH = l.firstOrNull { it.text.lowercase().contains("sk") && it.text.length > 20 }?.height ?: 0f
        assertTrue("wysokość napisu KAMIS ($kamisH) powinna być większa niż drobnego druku ($smallH)", smallH == 0f || kamisH > smallH * 2)
        // i z tego odczytu dopasowanie wskazuje właściwy produkt
        val top = PhotoMatcher(list).suggest(OcrText.evidence(l), 3).first().product.name
        assertEquals("KAMIS CURRY 20G", top)
    }
}
