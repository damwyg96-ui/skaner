package pl.magazyn.skaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Testy dopasowania napisów z opakowania do nazw produktów, na prawdziwych nazwach z Bazy
 * (plik nazwy_kamix.txt: same nazwy, bez cen, kodów i symboli).
 * Teksty "z opakowania" są pisane ręcznie: pełne słowa tak, jak stoją na etykiecie (nazwy w Bazie to skróty hurtowni).
 */
class PhotoMatcherTest {

    private fun realNames(): List<String> {
        val stream = PhotoMatcherTest::class.java.getResourceAsStream("/nazwy_kamix.txt")
        assertNotNull("brak pliku nazwy_kamix.txt w zasobach testów", stream)
        return stream!!.bufferedReader(Charsets.UTF_8).readLines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    private val products: List<Product> by lazy {
        realNames().mapIndexed { i, name ->
            Product(row = 2 + i, code = "", name = name, stock = "1", unit = "szt.", price = "1", vat = "23")
        }
    }
    private val matcher: PhotoMatcher by lazy { PhotoMatcher(products) }

    /** Linie tekstu o równej (dużej) wysokości. */
    private fun big(vararg texts: String): List<OcrLine> = texts.map { OcrLine(it, 40f) }

    private fun names(ev: Evidence, limit: Int = 8): List<String> = matcher.suggest(ev, limit).map { it.product.name }

    @Test
    fun skrotyHurtowniPasujaDoPelnychSlow() {
        val ev = OcrText.evidence(big("KAMIS", "Przyprawa do kurczaka po staropolsku", "25 g"))
        val top = names(ev, 3)
        assertEquals("KAMIS PRZYPR.DO KURCZ.PO STARO.25G", top.firstOrNull())
    }

    @Test
    fun marka_i_nazwa_wystarczaja() {
        val ev = OcrText.evidence(big("Kamis", "Curry", "20 g"))
        assertEquals("KAMIS CURRY 20G", names(ev, 1).first())
    }

    @Test
    fun gramaturaRozdzielaWarianty() {
        val half = names(OcrText.evidence(big("Coca-Cola", "0,5 l")), 3)
        assertTrue("0,5 l powinno być wyżej niż 2 l: $half", half.first().startsWith("COCA-COLA 0.5 L"))
        val big = names(OcrText.evidence(big("Coca-Cola", "850 ml")), 3)
        assertTrue("850 ml = 0.85 L: $big", big.first().startsWith("COCA-COLA 0.85 L"))
        val can = names(OcrText.evidence(big("Coca-Cola", "330 ml")), 3)
        assertTrue("330 ml = 0.33 L: $can", can.first().startsWith("COCA-COLA 0.33 L"))
        val cl = names(OcrText.evidence(big("Coca-Cola", "33cl")), 3)
        assertTrue("33cl = 0.33 L: $cl", cl.first().startsWith("COCA-COLA 0.33 L"))
    }

    @Test
    fun logoZlaneWJednoSlowoNieGubiMarki() {
        val ev = OcrText.evidence(big("CocaCola", "0,5 l"))
        assertTrue(names(ev, 5).any { it.startsWith("COCA-COLA 0.5 L") })
    }

    @Test
    fun drobnyDrukNieWygrywaZNazwaZPrzodu() {
        val lines = listOf(
            OcrLine("Hochland", 60f), OcrLine("Gouda", 55f), OcrLine("ser w plastrach 135 g", 40f),
            OcrLine("Składniki: mleko pasteryzowane, sól, kultury bakterii, kwasek", 10f),
            OcrLine("Przechowywać w temperaturze od 2 do 6 C. Najlepiej spożyć przed końcem", 9f)
        )
        val top = names(OcrText.evidence(lines), 3)
        assertEquals("HOCHLAND SER KROJONY W PLAST.135G GOUDA", top.first())
        assertFalse("pospolite MLEKO z drobnego druku nie powinno wygrać", top.first().startsWith("MLEKO"))
    }

    @Test
    fun literowkaOcrNieMaZnaczenia() {
        val ev = OcrText.evidence(big("Krakus", "Parowki z szynki", "200 g"))
        assertEquals("KRAKUS PARÓWKI Z SZYNKI 200g", names(ev, 1).first())
        val typo = OcrText.evidence(big("Krakus", "Parowkl z szynkl", "200 g"))
        assertTrue(names(typo, 3).contains("KRAKUS PARÓWKI Z SZYNKI 200g"))
    }

    @Test
    fun pustyObrazNieDajeZadnychPropozycji() {
        assertTrue(matcher.suggest(Evidence.EMPTY).isEmpty())
        assertTrue(matcher.suggest(OcrText.evidence(big("a", "x y"))).isEmpty())
    }

    @Test
    fun obcyTekstNieDajeMocnegoDopasowania() {
        val ev = OcrText.evidence(big("Zxqvbn Wjkrtpl", "Ghdfsq"))
        assertTrue(matcher.suggest(ev).isEmpty())
    }

    @Test
    fun gramaturyPoprawnieRozpoznawane() {
        fun q(s: String) = OcrText.quantities(OcrText.fold(s))
        assertEquals(listOf(Qty('g', 4000)), q("400 g"))
        assertEquals(listOf(Qty('g', 4000)), q("400g"))
        assertEquals(listOf(Qty('m', 5000)), q("0,5 l"))
        assertEquals(listOf(Qty('m', 5000)), q("500 ml"))
        assertEquals(listOf(Qty('m', 3300)), q("33 cl"))
        assertEquals(listOf(Qty('g', 10000)), q("1 kg"))
        assertEquals(listOf(Qty('g', 1250)), q("125 g"))
        assertEquals(listOf(Qty('g', 1000)), q("10 dag"))
        assertTrue(q("brak gramatury 3x").isEmpty())
        assertEquals(listOf(Qty('m', 5000)), q("TYMBARK ASEPTIC 0,5L NAP.JAB-MIĘ/12".lowercase()))
    }

    @Test
    fun oknoKlatekOslabiaPojedynczeBledy() {
        val w = EvidenceWindow(5)
        w.add(OcrText.evidence(big("Kamis", "Curry", "20 g", "Xqzw")))
        w.add(OcrText.evidence(big("Kamis", "Curry", "20 g")))
        w.add(OcrText.evidence(big("Kamis", "Curry")))
        val c = w.combined()
        assertEquals(1.0, c.words["kamis"]!!, 1e-9)
        assertEquals(0.5, c.words["xqzw"]!!, 1e-9)
        assertTrue(c.quantities.contains(Qty('g', 200)))
        w.clear()
        assertTrue(w.combined().isEmpty)
    }

    @Test
    fun poziomyPewnosciSaTrzy() {
        assertEquals(3, PhotoMatch(products[0], 0.9).level)
        assertEquals(2, PhotoMatch(products[0], 0.6).level)
        assertEquals(1, PhotoMatch(products[0], 0.4).level)
    }

    /** Dla każdego produktu: jego własna nazwa jako tekst z opakowania (skróty bez rozwijania) ma dać go w pierwszej trójce. */
    @Test
    fun wlasnaNazwaZnajdujeProdukt() {
        var ok = 0
        var n = 0
        for (p in products) {
            val ev = OcrText.evidence(big(p.name))
            if (ev.words.isEmpty()) continue
            n++
            if (matcher.suggest(ev, 5).any { it.product.name == p.name }) ok++
        }
        val share = ok.toDouble() / n
        println("własna nazwa w pierwszej piątce: $ok z $n (${(share * 100).toInt()}%)")
        assertTrue("za mało trafień: $share", share >= 0.97)
    }

    /** Ta sama nazwa, ale z brakującym słowem, literówką i dużą ilością obcego drobnego druku. */
    @Test
    fun nazwaZeSzumemDajeProduktWPierwszejPiatce() {
        val rnd = Random(12345)
        val noise = ("woda cukier sol mleko maka olej aromat barwnik skladniki wartosc energetyczna tluszcz weglowodany bialko produkt " +
            "najlepiej spozycia przechowywac miejscu suchym chlodnym naturalne konserwantow zawiera mogacych slady orzechow soi gluten " +
            "polska producent importer adres termin przydatnosci partia numer porcja opakowanie").split(" ")
        var ok = 0
        var n = 0
        for (p in products) {
            val toks = OcrText.fold(p.name).split(Regex("[^a-z0-9,.]+")).filter { it.isNotEmpty() }.toMutableList()
            if (toks.count { OcrText.words(it).isNotEmpty() } < 3) continue
            // wyrzuć jedno losowe słowo (nie gramaturę) i zepsuj jedną literę w innym
            val idxWords = toks.indices.filter { OcrText.words(toks[it]).isNotEmpty() && OcrText.words(toks[it])[0].length >= 4 }
            if (idxWords.size < 3) continue
            val drop = idxWords[rnd.nextInt(idxWords.size)]
            val bad = idxWords.filter { it != drop }[rnd.nextInt(idxWords.size - 1)]
            val w = toks[bad]
            toks[bad] = w.substring(0, 1) + "q" + w.substring(2)
            toks.removeAt(drop)
            val lines = ArrayList<OcrLine>()
            lines.add(OcrLine(toks.joinToString(" "), 40f))
            for (i in 0 until 6) lines.add(OcrLine((0 until 4).joinToString(" ") { noise[rnd.nextInt(noise.size)] }, 9f))
            n++
            if (matcher.suggest(OcrText.evidence(lines), 5).any { it.product.name == p.name }) ok++
        }
        val share = ok.toDouble() / n
        println("z szumem w pierwszej piątce: $ok z $n (${(share * 100).toInt()}%)")
        assertTrue("za mało trafień z szumem: $share", share >= 0.85)
    }

    @Test
    fun szybkoscJednegoDopasowania() {
        val ev = OcrText.evidence(big("Kamis", "Przyprawa do gulaszu", "25 g", "Wartosc energetyczna", "Skladniki papryka sol cebula"))
        matcher.suggest(ev)   // rozgrzewka
        val t0 = System.nanoTime()
        repeat(20) { matcher.suggest(ev) }
        val ms = (System.nanoTime() - t0) / 20 / 1_000_000.0
        println("jedno dopasowanie: %.1f ms (%d produktów)".format(ms, matcher.size))
        assertTrue("za wolno: $ms ms", ms < 250.0)
    }

    /** Te same trzy produkty i napisy, których używają testy na emulatorze (FotoFlowTest): sprawdzamy wynik tutaj, żeby test na emulatorze nie zależał od przypadku. */
    @Test
    fun scenariuszTestuNaEmulatorze() {
        val list = listOf(
            Product(34, "5900084266345", "KAMIS CURRY 20G", "12", "szt.", "1.99", "23%"),
            Product(35, "", "KAMIS PRZYPR.DO GULASZU 25G", "4", "szt.", "2.1", "23%"),
            Product(36, "5900000000017", "MLEKO 3,2% BUTELKA 1L", "30", "szt.", "3.1", "5%")
        )
        val m = PhotoMatcher(list)
        val gulasz = m.suggest(OcrText.evidence(big("Kamis", "Przyprawa do gulaszu", "25 g", "Skład: papryka, sól, cebula, czosnek")), 8)
        assertEquals("KAMIS PRZYPR.DO GULASZU 25G", gulasz.first().product.name)
        val curry = m.suggest(OcrText.evidence(big("Kamis", "Curry", "20 g")), 8)
        assertEquals("KAMIS CURRY 20G", curry.first().product.name)
        val drobny = m.suggest(OcrText.evidence(listOf(OcrLine("KAMIS", 150f), OcrLine("CURRY", 120f), OcrLine("20 g", 70f), OcrLine("Skład: kurkuma, kolendra, pieprz, papryka, czosnek, imbir", 22f))), 3)
        assertEquals("KAMIS CURRY 20G", drobny.first().product.name)
    }
}

class PhotoRegionTest {
    @Test
    fun widokOTymSamymKadrzeCoObrazPokazujeCalyObrazDoWysokosciOkna() {
        // widok 360x640 pokazuje obraz 1080x1920 w skali 1/3; okno = górne 320 pikseli widoku = górna połowa obrazu
        val r = PhotoRegion.visible(1080, 1920, 360, 640, 320)!!
        assertEquals(0f, r.left, 0.5f)
        assertEquals(1080f, r.right, 0.5f)
        assertEquals(0f, r.top, 0.5f)
        assertEquals(960f, r.bottom, 0.5f)
    }

    @Test
    fun wezszyWidokUcinaBokiObrazu() {
        // widok 360x780 (węższy niż kadr 9:16): obraz jest skalowany do wysokości, boki są obcięte
        val r = PhotoRegion.visible(1080, 1920, 360, 780, 250)!!
        assertTrue("lewy brzeg obciety: ${r.left}", r.left > 40f && r.left < 120f)
        assertTrue("prawy brzeg obciety: ${r.right}", r.right < 1040f && r.right > 960f)
        assertEquals(0f, r.top, 0.5f)
        assertTrue("dol okna ok. 250/780 wysokosci: ${r.bottom}", r.bottom > 580f && r.bottom < 640f)
    }

    @Test
    fun szerszyWidokUcinaGoreIDolObrazu() {
        // widok 400x300 pokazuje środek obrazu 1080x1920; okno = cały widok
        val r = PhotoRegion.visible(1080, 1920, 400, 300, 300)!!
        assertEquals(0f, r.left, 0.5f)
        assertEquals(1080f, r.right, 0.5f)
        assertTrue(r.top > 400f && r.bottom < 1500f)
        assertEquals(810f, r.bottom - r.top, 2f)
    }

    @Test
    fun nieznaneRozmiaryNieFiltruja() {
        assertEquals(null, PhotoRegion.visible(0, 1920, 360, 640, 300))
        assertEquals(null, PhotoRegion.visible(1080, 1920, 0, 640, 300))
        assertEquals(null, PhotoRegion.visible(1080, 1920, 360, 640, 0))
    }

    @Test
    fun prostokatSprawdzaSrodekLinii() {
        val r = PhotoRegion.Rect(0f, 0f, 100f, 50f)
        assertTrue(r.contains(10f, 10f))
        assertFalse(r.contains(10f, 60f))
    }
}
