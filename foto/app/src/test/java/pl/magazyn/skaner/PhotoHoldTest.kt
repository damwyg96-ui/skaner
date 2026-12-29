package pl.magazyn.skaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Testy przytrzymywania listy propozycji (lista nie znika, gdy produkt wyjdzie z kadru) oraz poprawy obrazu. */
class PhotoHoldTest {

    private fun p(row: Int, name: String = "P$row") = Product(row, "", name, "1", "szt.", "1", "23%")
    private fun m(row: Int, score: Double) = PhotoMatch(p(row), score)

    @Test
    fun pierwszyWynikJestPokazany() {
        val h = PhotoHold()
        assertTrue(h.update(listOf(m(2, 0.9), m(3, 0.6))))
        assertEquals(listOf(2, 3), h.shown.map { it.product.row })
        assertFalse(h.held)
    }

    @Test
    fun pustyOdczytNieKasujeListyAleOznaczaPrzytrzymanie() {
        val h = PhotoHold()
        h.update(listOf(m(2, 0.9)))
        assertFalse(h.update(emptyList()))
        assertEquals(listOf(2), h.shown.map { it.product.row })
        assertTrue(h.held)
        h.markEmpty()
        assertTrue(h.held)
    }

    @Test
    fun pustyOdczytBezListyNicNieZmienia() {
        val h = PhotoHold()
        assertFalse(h.update(emptyList()))
        h.markEmpty()
        assertFalse(h.held)
        assertTrue(h.shown.isEmpty())
    }

    @Test
    fun smieciPoWyjsciuProduktuZKadruNieZastepujaDobrejListy() {
        val h = PhotoHold()
        h.update(listOf(m(2, 0.92), m(3, 0.6)))
        // produkt wyszedł z kadru: w napisach tło, słabe dopasowania do innych produktów
        assertFalse(h.update(listOf(m(7, 0.40), m(8, 0.35))))
        assertEquals(2, h.shown[0].product.row)
        assertTrue(h.held)
        // nawet "możliwe" dopasowanie innego produktu nie wystarcza, gdy poprzedni wciąż pasuje podobnie
        assertFalse(h.update(listOf(m(7, 0.58), m(2, 0.55))))
        assertEquals(2, h.shown[0].product.row)
    }

    @Test
    fun wyraznieInnyProduktZastepujeListe() {
        val h = PhotoHold()
        h.update(listOf(m(2, 0.92)))
        assertTrue(h.update(listOf(m(9, 0.85), m(2, 0.2))))
        assertEquals(9, h.shown[0].product.row)
        assertFalse(h.held)
    }

    @Test
    fun odczytTegoSamegoProduktuOdswiezaListeAleSlabszyOdczytJejNieNiszczy() {
        val h = PhotoHold()
        h.update(listOf(m(2, 0.90), m(3, 0.5)))
        // ten sam produkt, minimalnie niższy wynik: odświeżenie (np. zmiana kolejności dalszych pozycji)
        assertTrue(h.update(listOf(m(2, 0.82), m(4, 0.6))))
        assertEquals(listOf(2, 4), h.shown.map { it.product.row })
        // produkt prawie wyszedł z kadru: wynik spada mocno, lista zostaje
        assertFalse(h.update(listOf(m(2, 0.45))))
        assertEquals(0.82, h.shown[0].score, 1e-9)
        assertTrue(h.held)
    }

    @Test
    fun slabaListaNieJestPrzytrzymywana() {
        val h = PhotoHold()
        h.update(listOf(m(2, 0.40)))
        assertTrue(h.update(listOf(m(5, 0.45))))
        assertEquals(5, h.shown[0].product.row)
    }

    @Test
    fun resetCzysci() {
        val h = PhotoHold()
        h.update(listOf(m(2, 0.9)))
        h.update(emptyList())
        h.reset()
        assertTrue(h.shown.isEmpty())
        assertFalse(h.held)
    }

    // ---- poprawa obrazu

    private fun solid(w: Int, h: Int, textColor: Int, bgColor: Int): IntArray =
        IntArray(w * h) { i -> if ((i % w) in (w / 3) until (2 * w / 3)) textColor else bgColor }

    private fun argb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun gray(px: Int) = px and 0xFF

    @Test
    fun czerwoneLiteryNaZielonymTleOTejSamejJasnosciSaCzytelneWKanale() {
        // jasność (0,299 R + 0,587 G + 0,114 B) obu kolorów jest prawie taka sama
        val red = argb(220, 30, 30)
        val green = argb(30, 127, 30)
        val px = solid(60, 20, red, green)
        assertTrue("w skali szarości różnicy prawie nie ma: ${ImageEnhance.spread(px)}", ImageEnhance.spread(px) < 40)
        assertEquals(0, ImageEnhance.bestChannelIndex(px))
        val out = ImageEnhance.bestChannel(px)
        val textPx = gray(out[30])
        val bgPx = gray(out[2])
        assertTrue("litera ${textPx} tło ${bgPx}", kotlin.math.abs(textPx - bgPx) > 200)
    }

    @Test
    fun zoltyNaBialymWybieraKanalNiebieski() {
        val px = solid(60, 20, argb(255, 230, 0), argb(255, 255, 255))
        assertEquals(2, ImageEnhance.bestChannelIndex(px))
        val out = ImageEnhance.bestChannel(px)
        assertTrue(kotlin.math.abs(gray(out[30]) - gray(out[2])) > 200)
    }

    @Test
    fun blademuObrazowiRozciagaKontrast() {
        val px = solid(60, 20, argb(150, 150, 150), argb(190, 190, 190))
        assertTrue(ImageEnhance.spread(px) < 60)
        val out = ImageEnhance.stretchedGray(px)
        assertTrue(ImageEnhance.spread(out) > 200)
    }

    @Test
    fun jednolityObrazIPustaTablicaNieSypia() {
        val flat = IntArray(100) { argb(10, 20, 30) }
        assertEquals(100, ImageEnhance.stretchedGray(flat).size)
        assertEquals(100, ImageEnhance.bestChannel(flat).size)
        assertEquals(0, ImageEnhance.stretchedGray(IntArray(0)).size)
        assertEquals(0, ImageEnhance.spread(IntArray(0)))
    }

    @Test
    fun laczenieLiniiZWariantowLiczyTaSamaLinieRaz() {
        val merged = OcrMerge.merge(
            listOf(OcrLine("KAMIS", 40f), OcrLine("Kamiś", 55f), OcrLine("Curry", 30f), OcrLine("  ", 10f), OcrLine("CURRY", 20f))
        )
        assertEquals(listOf("Kamiś", "Curry"), merged.map { it.text })
        assertEquals(55f, merged[0].height, 0f)
        assertEquals(30f, merged[1].height, 0f)
    }
}
