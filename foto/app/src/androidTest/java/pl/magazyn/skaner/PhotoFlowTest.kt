package pl.magazyn.skaner

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Testy dodatku "Foto" (rozpoznawanie po zdjęciu) w pełnej aplikacji: te same ekrany i ten sam odbiornik co w Skanerze 4. */
@RunWith(AndroidJUnit4::class)
class PhotoFlowTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private var pc: MockPc? = null

    private val curry = listOf("2", "5900084266345", "KAMIS CURRY 20G", "12", "szt.", "1.99", "23%", "", "", "")
    private val gulasz = listOf("3", "", "KAMIS PRZYPR.DO GULASZU 25G", "4", "szt.", "2.1", "23%", "", "", "")
    private val mleko = listOf("4", "5900000000017", "MLEKO 3,2% BUTELKA 1L", "30", "szt.", "3.1", "5%", "", "", "")
    private val gulaszName = "KAMIS PRZYPR.DO GULASZU 25G"

    @Before
    fun setUp() {
        MainActivity.pollingEnabled = false
        MainActivity.photoCameraOcr = false
        clearData()
    }

    @After
    fun tearDown() {
        pc?.stop()
        MainActivity.pollingEnabled = false
        MainActivity.photoCameraOcr = true
        MainActivity.scanTimeoutMs = 6000
        MainActivity.qtyTimeoutMs = 20000
        clearData()
    }

    private fun clearData() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("produkty_") }?.forEach { it.delete() }
    }

    private fun plist(vararg prods: List<String>): String =
        (listOf("OK", "PLIST", "2", "0", prods.size.toString()) + prods.flatMap { it }).joinToString("\t")

    /** Atrapa odbiornika 3.4 (protokół 8) z trzema produktami. */
    private fun startPc(extra: (String) -> String? = { null }): MockPc {
        val mock = MockPc(5599) { line ->
            extra(line) ?: when (line) {
                "1234|PING|", "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t8\t3\t1\t14:32:05\t0"
                "1234|LISTALL|2\t8" -> plist(curry, gulasz, mleko)
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        return mock
    }

    private fun setPrefs() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().clear()
            .putString("ip", "127.0.0.1").putString("port", "5599").putString("pin", "1234").putBoolean("phoneQty", true).commit()
    }

    private fun launchReady(mock: MockPc): ActivityScenario<MainActivity> {
        MainActivity.pollingEnabled = true
        val sc = ActivityScenario.launch(MainActivity::class.java)
        waitFor("pobranie listy z kodami dodatkowymi") { mock.received.contains("1234|LISTALL|2\t8") }
        waitFor("połączenie") { text(sc, R.id.statusChip) == "● Połączono" }
        Thread.sleep(700)
        return sc
    }

    // ---------------------------------------------------------------- narzędzia

    private fun text(sc: ActivityScenario<MainActivity>, id: Int): String {
        var s = ""
        sc.onActivity { s = it.findViewById<TextView>(id).text.toString() }
        return s
    }

    private fun visibility(sc: ActivityScenario<MainActivity>, id: Int): Int {
        var v = View.GONE
        sc.onActivity { v = it.findViewById<View>(id).visibility }
        return v
    }

    private fun visible(sc: ActivityScenario<MainActivity>, id: Int) = visibility(sc, id) == View.VISIBLE

    private fun click(sc: ActivityScenario<MainActivity>, id: Int) {
        sc.onActivity { it.findViewById<View>(id).performClick() }
    }

    private fun setText(sc: ActivityScenario<MainActivity>, id: Int, value: String) {
        sc.onActivity { it.findViewById<EditText>(id).setText(value) }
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

    private fun clickChild(sc: ActivityScenario<MainActivity>, id: Int, index: Int) {
        sc.onActivity { it.findViewById<ViewGroup>(id).getChildAt(index).performClick() }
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
        Thread.sleep(500)
        val ua = InstrumentationRegistry.getInstrumentation().uiAutomation
        val pfd = ua.executeShellCommand("screencap -p /sdcard/Download/$name.png")
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private fun lines(vararg l: Pair<String, Float>): List<OcrLine> = l.map { OcrLine(it.first, it.second) }

    private fun gulaszLines() = lines("Kamis" to 60f, "Przyprawa do gulaszu" to 50f, "25 g" to 30f, "Skład: papryka, sól, cebula, czosnek" to 9f)

    private fun feed(sc: ActivityScenario<MainActivity>, l: List<OcrLine>) {
        sc.onActivity { it.onPhotoLines(l) }
    }

    /** Otwiera Foto z ekranu głównego i czeka, aż okno z aparatem będzie gotowe. */
    private fun openPhoto(sc: ActivityScenario<MainActivity>) {
        click(sc, R.id.photoBtn)
        waitFor("okno Foto") { visible(sc, R.id.searchOverlay) && visible(sc, R.id.photoBar) }
    }

    // ---------------------------------------------------------------- testy

    @Test
    fun a_przycisk_foto_otwiera_aparat_i_propozycje_z_napisow() {
        val mock = startPc()
        setPrefs()
        val sc = launchReady(mock)
        shot("p01_ekran_glowny_z_przyciskiem_foto")
        openPhoto(sc)
        assertEquals("Foto: wł.", text(sc, R.id.photoToggleBtn))
        assertEquals("Excel: Dodawanie", text(sc, R.id.photoModeView))
        assertEquals("pasek górny schowany, żeby nie zasłaniał aparatu", View.INVISIBLE, visibility(sc, R.id.topBar))
        assertEquals("ramka kodu kreskowego schowana", View.GONE, visibility(sc, R.id.scanFrame))
        assertEquals(View.GONE, visibility(sc, R.id.searchHint))
        assertTrue(text(sc, R.id.searchTitle).startsWith("Foto: "))
        waitFor("komunikat o oczekiwaniu na napisy") { text(sc, R.id.searchStatus).contains("Czekam na napisy") }
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        val first = childText(sc, R.id.searchResults, 0)
        assertTrue(first, first.startsWith(gulaszName))
        assertTrue("kropki pewności: $first", first.contains("●●●"))
        assertTrue(first, first.contains("BEZ KODU"))
        assertTrue(text(sc, R.id.searchStatus).contains("kropki"))
        // lista pochodzi z telefonu: komputer nie dostaje żadnych poleceń szukania
        assertFalse(mock.received.any { it.contains("|SEARCH|") })
        // aparat po przełączeniu rozdzielczości działa (brak karty z błędem)
        Thread.sleep(2000)
        assertFalse("karta z błędem aparatu", visible(sc, R.id.cardGroup))
        shot("p02_foto_propozycje")
        sc.close()
    }

    @Test
    fun b_wybor_z_propozycji_dodaje_ilosc_tak_jak_po_wyszukaniu() {
        val sel = "1234|SELECT|3\t$gulaszName"
        val mock = startPc { line ->
            when (line) {
                sel -> "OK\tFOUND\tADD\t$gulaszName\t4\tszt.\t2.1\t23%\t3\t"
                "1234|QTY|1" -> "OK\tDONE\tDodano 1 szt. do: $gulaszName (było 4, jest 5)"
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady(mock)
        openPhoto(sc)
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        clickChild(sc, R.id.searchResults, 0)
        waitFor("karta wybranego produktu") { text(sc, R.id.nameView) == gulaszName }
        // Foto się zamyka, a aparat wraca do kodów kreskowych
        assertFalse(visible(sc, R.id.searchOverlay))
        assertFalse(visible(sc, R.id.photoBar))
        assertEquals(View.VISIBLE, visibility(sc, R.id.topBar))
        assertEquals(View.VISIBLE, visibility(sc, R.id.scanFrame))
        assertTrue(mock.received.contains(sel))
        shot("p03_karta_po_wyborze_z_foto")
        click(sc, R.id.confirmBtn)
        waitFor("zapis ilości") { text(sc, R.id.recentView).contains("Dodano 1 szt.") }
        val r = mock.received
        assertTrue(r.toString(), r.indexOf(sel) < r.indexOf("1234|QTY|1"))
        sc.close()
    }

    @Test
    fun c_foto_dziala_tez_w_edycji_produktu() {
        val mock = startPc { line ->
            if (line == "1234|GETPROD|3") "OK\tPRODUCT\t3\t\t$gulaszName\t4\tszt.\t2.1\t23%" else null
        }
        setPrefs()
        val sc = launchReady(mock)
        click(sc, R.id.editSearchBtn)
        waitFor("okno edycji") { visible(sc, R.id.searchOverlay) }
        assertEquals("Edytuj produkt", text(sc, R.id.searchTitle))
        assertTrue(visible(sc, R.id.photoToggleBtn))
        click(sc, R.id.photoToggleBtn)
        waitFor("tryb Foto") { visible(sc, R.id.photoBar) }
        assertTrue(text(sc, R.id.searchTitle).contains("edytuj produkt"))
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        assertTrue(text(sc, R.id.searchStatus).contains("do edycji"))
        clickChild(sc, R.id.searchResults, 0)
        waitFor("formularz edycji") { visible(sc, R.id.newProdOverlay) }
        assertEquals(gulaszName, text(sc, R.id.npName))
        assertEquals("Edytuj produkt", text(sc, R.id.npTitle))
        assertFalse(visible(sc, R.id.photoBar))
        assertEquals(View.VISIBLE, visibility(sc, R.id.topBar))
        shot("p04_edycja_po_foto")
        sc.close()
    }

    @Test
    fun d_foto_pomaga_przypisac_zeskanowany_kod_do_produktu() {
        val newCode = "5900000000999"
        val assign = "1234|ASSIGNCODE|3\t$gulaszName\t$newCode"
        val scans = java.util.concurrent.atomic.AtomicInteger(0)
        val mock = startPc { line ->
            when (line) {
                "1234|SCAN|$newCode" -> if (scans.getAndIncrement() == 0) "OK\tNOTFOUND\tADD" else "OK\tFOUND\tADD\t$gulaszName\t4\tszt.\t2.1\t23%\t3\t$newCode"
                assign -> "OK\tASSIGNED\tPrzypisano kod $newCode do: $gulaszName"
                else -> null
            }
        }
        setPrefs()
        val sc = launchReady(mock)
        sc.onActivity { it.onCode(newCode) }
        waitFor("karta: nie ma w bazie") { text(sc, R.id.modeChip) == "NIE MA W BAZIE" }
        click(sc, R.id.editBtn)
        waitFor("okno przypisania") { visible(sc, R.id.searchOverlay) }
        click(sc, R.id.photoToggleBtn)
        waitFor("tryb Foto") { visible(sc, R.id.photoBar) }
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        assertTrue(text(sc, R.id.searchStatus).contains("do którego ma należeć kod"))
        clickChild(sc, R.id.searchResults, 0)
        waitFor("okienko potwierdzenia") { var d = false; sc.onActivity { d = it.openDialog != null }; d }
        assertFalse("bez potwierdzenia nic nie idzie do komputera", mock.received.any { it.contains("|ASSIGNCODE|") })
        sc.onActivity { it.openDialog!!.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick() }
        waitFor("karta produktu po przypisaniu") { text(sc, R.id.nameView) == gulaszName }
        assertTrue(mock.received.contains(assign))
        assertFalse(visible(sc, R.id.photoBar))
        sc.close()
    }

    @Test
    fun e_wpisywanie_nazwy_dziala_obok_aparatu_i_wylaczenie_foto_przywraca_ekran() {
        val mock = startPc()
        setPrefs()
        val sc = launchReady(mock)
        openPhoto(sc)
        feed(sc, gulaszLines())
        waitFor("propozycje z aparatu") { childCount(sc, R.id.searchResults) > 0 && childText(sc, R.id.searchResults, 0).startsWith(gulaszName) }
        // ręczne szukanie ma pierwszeństwo, dopóki jest wpisany tekst
        setText(sc, R.id.searchInput, "mleko")
        waitFor("wynik ręcznego szukania") { childCount(sc, R.id.searchResults) == 1 && childText(sc, R.id.searchResults, 0).startsWith("MLEKO") }
        assertFalse("ręczne wyniki bez kropek pewności", childText(sc, R.id.searchResults, 0).contains("●"))
        // nowe napisy z aparatu nie nadpisują wpisanego wyniku
        feed(sc, lines("Kamis" to 60f, "Curry" to 60f, "20 g" to 30f))
        Thread.sleep(600)
        assertTrue(childText(sc, R.id.searchResults, 0).startsWith("MLEKO"))
        // po wyczyszczeniu pola wracają propozycje z aparatu (curry z ostatnich napisów)
        setText(sc, R.id.searchInput, "")
        feed(sc, lines("Kamis" to 60f, "Curry" to 60f, "20 g" to 30f))
        waitFor("propozycje po wyczyszczeniu pola") { childCount(sc, R.id.searchResults) > 0 && childText(sc, R.id.searchResults, 0).startsWith("KAMIS CURRY 20G") }
        // wyłączenie Foto: wraca zwykłe okno szukania
        click(sc, R.id.photoToggleBtn)
        waitFor("Foto wyłączone") { !visible(sc, R.id.photoBar) }
        assertEquals("Foto", text(sc, R.id.photoToggleBtn))
        assertEquals("Szukaj produktu", text(sc, R.id.searchTitle))
        assertEquals(View.VISIBLE, visibility(sc, R.id.searchHint))
        assertEquals(View.VISIBLE, visibility(sc, R.id.topBar))
        assertTrue(visible(sc, R.id.searchOverlay))
        // zamknięcie okna: karta nie wisi, skanowanie kodów działa jak zawsze
        click(sc, R.id.searchCloseBtn)
        waitFor("okno zamknięte") { !visible(sc, R.id.searchOverlay) }
        assertEquals(View.VISIBLE, visibility(sc, R.id.scanFrame))
        sc.close()
    }

    @Test
    fun f_tryb_foto_nie_wlacza_sie_bez_listy_produktow() {
        // stary odbiornik (protokół 4): nie ma listy na telefonie, więc nie ma z czego rozpoznawać
        val mock = MockPc(5599) { line ->
            when (line) {
                "1234|PING|", "1234|PING|FULL" -> "OK\tPING\tCOM\tADD\t4\t1"
                "1234|CANCEL|" -> "OK\tCANCELED"
                else -> "ERR\tBłąd testu: $line"
            }
        }
        pc = mock
        setPrefs()
        MainActivity.pollingEnabled = true
        val sc = ActivityScenario.launch(MainActivity::class.java)
        waitFor("połączenie") { text(sc, R.id.statusChip) == "● Połączono" }
        click(sc, R.id.photoBtn)
        waitFor("okno szukania") { visible(sc, R.id.searchOverlay) }
        assertFalse(visible(sc, R.id.photoBar))
        assertTrue(text(sc, R.id.searchStatus).contains("odbiornik"))
        sc.close()
    }

    @Test
    fun g_odczyt_napisow_z_prawdziwego_obrazu_prowadzi_do_wlasciwego_produktu() {
        val bmp = Bitmap.createBitmap(1080, 700, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.BLACK
        p.isFakeBoldText = true
        p.textSize = 150f
        c.drawText("KAMIS", 60f, 190f, p)
        p.textSize = 90f
        c.drawText("GULASZU", 60f, 330f, p)
        p.isFakeBoldText = false
        p.textSize = 70f
        c.drawText("25 g", 60f, 450f, p)
        p.textSize = 22f
        c.drawText("Skład: papryka, sól, cebula, czosnek, majeranek, pieprz", 60f, 620f, p)
        val got = AtomicReference<List<OcrLine>?>()
        val latch = CountDownLatch(1)
        OcrAnalyzer.recognize(bmp) { got.set(it); latch.countDown() }
        assertTrue("ML Kit nie odpowiedział w 60 s", latch.await(60, TimeUnit.SECONDS))
        val l = got.get()
        assertNotNull("ML Kit zwrócił błąd", l)
        val joined = l!!.joinToString(" | ") { it.text + "@" + it.height }
        println("OCR: $joined")
        val products = listOf(curry, gulasz, mleko).map {
            Product(it[0].toInt(), it[1], it[2], it[3], it[4], it[5], it[6])
        }
        val top = PhotoMatcher(products).suggest(OcrText.evidence(l), 3).firstOrNull()?.product?.name
        assertEquals("odczyt: $joined", gulaszName, top)
    }

    @Test
    fun h_zatrzymanie_podgladu_blokuje_zmiane_propozycji() {
        val mock = startPc()
        setPrefs()
        val sc = launchReady(mock)
        openPhoto(sc)
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        click(sc, R.id.photoFreezeBtn)
        assertEquals("Wznów", text(sc, R.id.photoFreezeBtn))
        feed(sc, lines("Mleko" to 60f, "butelka" to 40f, "1 l" to 30f))
        Thread.sleep(800)
        assertTrue("po zatrzymaniu nowe napisy są ignorowane", childText(sc, R.id.searchResults, 0).startsWith(gulaszName))
        click(sc, R.id.photoFreezeBtn)
        assertEquals("Zatrzymaj", text(sc, R.id.photoFreezeBtn))
        feed(sc, lines("Mleko" to 60f, "butelka" to 40f, "1 l" to 30f))
        waitFor("po wznowieniu liczą się nowe napisy") { childCount(sc, R.id.searchResults) > 0 && childText(sc, R.id.searchResults, 0).startsWith("MLEKO") }
        sc.close()
    }

    // ---------------------------------------------------------------- lista nie znika

    @Test
    fun i_lista_nie_znika_gdy_produkt_wyjdzie_z_kadru_a_wyczysc_ja_kasuje() {
        val mock = startPc()
        setPrefs()
        val sc = launchReady(mock)
        openPhoto(sc)
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 && childText(sc, R.id.searchResults, 0).startsWith(gulaszName) }
        assertTrue(text(sc, R.id.photoHintView), text(sc, R.id.photoHintView).startsWith("Odczytano:"))
        assertTrue(text(sc, R.id.photoHintView), text(sc, R.id.photoHintView).contains("Przyprawa do gulaszu"))
        // produkt uciekł z kadru: kilka pustych klatek, potem śmieci
        repeat(4) { feed(sc, emptyList()) }
        repeat(3) { feed(sc, lines("Skład: woda, sól" to 9f, "Ala ma kota" to 20f)) }
        Thread.sleep(800)
        assertEquals("lista została", 1, childCount(sc, R.id.searchResults))
        assertTrue(childText(sc, R.id.searchResults, 0).startsWith(gulaszName))
        assertTrue(text(sc, R.id.searchStatus), text(sc, R.id.searchStatus).startsWith("Przytrzymane"))
        shot("p05_lista_przytrzymana")
        // propozycję można normalnie wybrać (to nadal kliknięcie w listę)
        // inny produkt, wyraźnie odczytany, zastępuje listę
        repeat(6) { feed(sc, lines("Mleko" to 60f, "butelka" to 40f, "1 l" to 30f)) }
        waitFor("nowy produkt zastępuje listę") { childCount(sc, R.id.searchResults) > 0 && childText(sc, R.id.searchResults, 0).startsWith("MLEKO") }
        assertFalse(text(sc, R.id.searchStatus), text(sc, R.id.searchStatus).startsWith("Przytrzymane"))
        // Wyczyść: lista znika, aparat zaczyna od zera
        click(sc, R.id.photoClearBtn)
        waitFor("lista wyczyszczona") { childCount(sc, R.id.searchResults) == 0 }
        assertTrue(text(sc, R.id.searchStatus), text(sc, R.id.searchStatus).contains("Czekam na napisy"))
        feed(sc, gulaszLines())
        waitFor("propozycje po wyczyszczeniu") { childCount(sc, R.id.searchResults) > 0 && childText(sc, R.id.searchResults, 0).startsWith(gulaszName) }
        sc.close()
    }

    @Test
    fun j_przytrzymana_lista_wraca_po_wpisaniu_i_wyczyszczeniu_pola() {
        val mock = startPc()
        setPrefs()
        val sc = launchReady(mock)
        openPhoto(sc)
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        repeat(6) { feed(sc, emptyList()) }
        setText(sc, R.id.searchInput, "mleko")
        waitFor("wynik ręczny") { childCount(sc, R.id.searchResults) == 1 && childText(sc, R.id.searchResults, 0).startsWith("MLEKO") }
        setText(sc, R.id.searchInput, "")
        waitFor("przytrzymana lista wraca") { childCount(sc, R.id.searchResults) == 1 && childText(sc, R.id.searchResults, 0).startsWith(gulaszName) }
        sc.close()
    }

    @Test
    fun k_wyczysc_i_podglad_odczytu_dzialaja_tez_po_zatrzymaniu() {
        val mock = startPc()
        setPrefs()
        val sc = launchReady(mock)
        openPhoto(sc)
        assertTrue(text(sc, R.id.photoHintView), text(sc, R.id.photoHintView).contains("ostrość"))
        feed(sc, gulaszLines())
        waitFor("propozycje") { childCount(sc, R.id.searchResults) > 0 }
        click(sc, R.id.photoFreezeBtn)
        assertTrue(text(sc, R.id.photoHintView), text(sc, R.id.photoHintView).contains("Wznów"))
        assertTrue(text(sc, R.id.photoHintView), text(sc, R.id.photoHintView).contains("Odczytano:"))
        feed(sc, emptyList())
        click(sc, R.id.photoClearBtn)
        waitFor("lista wyczyszczona") { childCount(sc, R.id.searchResults) == 0 }
        click(sc, R.id.photoFreezeBtn)
        feed(sc, emptyList())
        waitFor("komunikat o braku napisów") { text(sc, R.id.photoHintView).startsWith("Nic nie odczytano") }
        shot("p06_nic_nie_odczytano")
        sc.close()
    }

    // ---------------------------------------------------------------- poprawa obrazu (kolorowe i stylizowane napisy)

    private data class Style(val name: String, val draw: (Canvas) -> Unit)

    private fun styles(): List<Style> {
        fun text(c: Canvas, p: Paint, big: Boolean) {
            p.isFakeBoldText = true
            p.textSize = 170f
            c.drawText("KAMIS", 60f, 210f, p)
            p.textSize = 100f
            c.drawText("CURRY", 60f, 350f, p)
            p.isFakeBoldText = false
            p.textSize = 80f
            c.drawText("20 g", 60f, 470f, p)
        }
        return listOf(
            Style("czarne_na_bialym") { c ->
                c.drawColor(Color.WHITE)
                val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.BLACK
                text(c, p, true)
            },
            Style("czerwone_na_zielonym_ta_sama_jasnosc") { c ->
                c.drawColor(Color.rgb(30, 127, 30))
                val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.rgb(220, 30, 30)
                text(c, p, true)
            },
            Style("zolte_na_bialym") { c ->
                c.drawColor(Color.WHITE)
                val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.rgb(255, 225, 0)
                text(c, p, true)
            },
            Style("niebieskie_na_fioletowym") { c ->
                c.drawColor(Color.rgb(120, 40, 160))
                val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.rgb(40, 110, 200)
                text(c, p, true)
            },
            Style("biale_z_czarnym_obrysem_na_gradiencie") { c ->
                val bg = Paint(); bg.shader = LinearGradient(0f, 0f, 1080f, 700f, Color.rgb(230, 60, 60), Color.rgb(60, 60, 230), Shader.TileMode.CLAMP)
                c.drawRect(0f, 0f, 1080f, 700f, bg)
                val stroke = Paint(Paint.ANTI_ALIAS_FLAG); stroke.color = Color.BLACK; stroke.style = Paint.Style.STROKE; stroke.strokeWidth = 14f
                text(c, stroke, true)
                val fill = Paint(Paint.ANTI_ALIAS_FLAG); fill.color = Color.WHITE
                text(c, fill, true)
            },
            Style("teczowy_gradient_kursywa_szeryfowa") { c ->
                c.drawColor(Color.rgb(25, 25, 60))
                val p = Paint(Paint.ANTI_ALIAS_FLAG)
                p.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
                p.shader = LinearGradient(0f, 0f, 1080f, 0f, intArrayOf(Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.MAGENTA), null, Shader.TileMode.CLAMP)
                text(c, p, true)
            }
        )
    }

    private fun readVariants(bmp: Bitmap): Map<String, List<OcrLine>> {
        val got = AtomicReference<Map<String, List<OcrLine>>?>()
        val latch = CountDownLatch(1)
        OcrAnalyzer.recognizeVariants(bmp) { got.set(it); latch.countDown() }
        assertTrue("ML Kit nie odpowiedział w 90 s", latch.await(90, TimeUnit.SECONDS))
        return got.get()!!
    }

    private fun hits(lines: List<OcrLine>): Int {
        val words = OcrText.evidence(lines).words.keys
        return listOf("kamis", "curry").count { it in words }
    }

    @Test
    fun l_pomiar_odczytu_kolorowych_napisow_w_wariantach_obrazu() {
        val products = listOf(curry, gulasz, mleko).map { Product(it[0].toInt(), it[1], it[2], it[3], it[4], it[5], it[6]) }
        val matcher = PhotoMatcher(products)
        var origHits = 0
        var unionHits = 0
        var total = 0
        var unionTop = 0
        for (st in styles()) {
            val bmp = Bitmap.createBitmap(1080, 700, Bitmap.Config.ARGB_8888)
            st.draw(Canvas(bmp))
            val v = readVariants(bmp)
            val union = OcrMerge.merge(v.values.flatten())
            val o = hits(v.getValue("oryginal"))
            val u = hits(union)
            origHits += o
            unionHits += u
            total += 2
            val top = matcher.suggest(OcrText.evidence(union), 1).firstOrNull()?.product?.name
            if (top == "KAMIS CURRY 20G") unionTop++
            println("WARIANTY ${st.name}: oryginal=${v.getValue("oryginal").joinToString("|") { it.text }} " +
                "kontrast=${v.getValue("kontrast").joinToString("|") { it.text }} kanal=${v.getValue("kanal").joinToString("|") { it.text }} " +
                "-> trafione słowa oryginal=$o razem=$u najlepszy=$top")
        }
        println("WARIANTY PODSUMOWANIE: słowa tylko oryginał $origHits/$total, z wariantami $unionHits/$total, produkt trafiony po połączeniu $unionTop/${styles().size}")
        assertTrue("poprawa obrazu nie może pogorszyć odczytu: $origHits -> $unionHits", unionHits >= origHits)
        assertTrue("zwykły czarny napis na białym musi być trafiony", unionTop >= 1)
    }
}
