package pl.magazyn.skaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeLookupTest {

    private fun p(row: Int, code: String, name: String, stock: String = "5", unit: String = "szt.") =
        Product(row = row, code = code, name = name, stock = stock, unit = unit, price = "1", vat = "5%")

    private val list = listOf(
        p(2, "5900000000017", "SOKOŁÓW PARÓWKI"),
        p(3, "", "BANANY", "1.5", "kg"),
        p(4, "012345678905", "MLEKO UHT 3,2%"),
        p(5, "5900000000017", "DUPLIKAT KODU"),
        p(6, "ABC-12", "WEWNĘTRZNY")
    )

    @Test
    fun znajduje_produkt_po_dokladnym_kodzie() {
        val idx = ProductIndex(list)
        assertEquals("SOKOŁÓW PARÓWKI", idx.findByCode("5900000000017")?.name)
        assertEquals("WEWNĘTRZNY", idx.findByCode("ABC-12")?.name)
    }

    @Test
    fun przy_dwoch_takich_samych_kodach_wygrywa_wyzszy_wiersz() {
        val idx = ProductIndex(list.reversed())
        assertEquals(2, idx.findByCode("5900000000017")?.row)
    }

    @Test
    fun nieznany_pusty_i_bez_kodu_to_null() {
        val idx = ProductIndex(list)
        assertNull(idx.findByCode("5900000000999"))
        assertNull(idx.findByCode(""))
        assertNull(idx.findByCode("BANANY"))
    }

    @Test
    fun warianty_12_i_13_cyfr_jak_w_odbiorniku() {
        val idx = ProductIndex(list)
        // w Bazie 12 cyfr, zeskanowane z zerem z przodu (13 cyfr) - i odwrotnie
        assertEquals("MLEKO UHT 3,2%", idx.findByCode("0012345678905")?.name)
        val idx2 = ProductIndex(listOf(p(2, "0012345678905", "MLEKO 13")))
        assertEquals("MLEKO 13", idx2.findByCode("012345678905")?.name)
    }

    @Test
    fun zmiana_stanu_widoczna_przy_wyszukaniu_po_kodzie() {
        val idx = ProductIndex(list)
        idx.updateStock(2, "27")
        assertEquals("27", idx.findByCode("5900000000017")?.stock)
    }

    @Test
    fun kod_ze_spacjami_w_bazie_jest_przycinany() {
        val idx = ProductIndex(listOf(p(2, " 5900000000024 ", "Z SPACJAMI")))
        assertEquals("Z SPACJAMI", idx.findByCode("5900000000024")?.name)
    }

    // ------------------------------------------------------------------ kody dodatkowe (kolumna K, protokół 8)

    private fun pk(row: Int, code: String, name: String, vararg extra: String) =
        Product(row = row, code = code, name = name, stock = "5", unit = "szt.", price = "1", vat = "5%", codes = extra.toList())

    private val multi = listOf(
        pk(2, "5900000000017", "SOKOŁÓW PARÓWKI", "5900000000101", "5900000000102"),
        pk(3, "", "BANANY", "2000000000015"),
        pk(4, "5901234123457", "MLEKO", "123456789999"),
        pk(5, "5909990000011", "INNY")
    )

    @Test
    fun znajduje_produkt_po_kodzie_dodatkowym() {
        val idx = ProductIndex(multi)
        assertEquals("SOKOŁÓW PARÓWKI", idx.findByCode("5900000000101")?.name)
        assertEquals("SOKOŁÓW PARÓWKI", idx.findByCode("5900000000102")?.name)
        assertEquals("SOKOŁÓW PARÓWKI", idx.findByCode("5900000000017")?.name)
        assertEquals("BANANY", idx.findByCode("2000000000015")?.name)     // produkt tylko z kodem dodatkowym
        assertNull(idx.findByCode("5900000000"))                          // fragment kodu to nie kod
    }

    @Test
    fun kod_dodatkowy_ma_te_same_warianty_12_13_cyfr() {
        val idx = ProductIndex(multi)
        assertEquals("MLEKO", idx.findByCode("0123456789999")?.name)
        assertEquals("MLEKO", idx.findByCode("123456789999")?.name)
    }

    @Test
    fun kod_glowny_ma_pierwszenstwo_przed_dodatkowym_jak_w_odbiorniku() {
        // ten sam kod jest głównym w wierszu 9 i dodatkowym w wierszu 3 (nie powinno się zdarzyć, ale odbiornik szuka najpierw w kolumnie C)
        val idx = ProductIndex(listOf(pk(3, "5900000000001", "A", "5900000000555"), pk(9, "5900000000555", "B")))
        assertEquals("B", idx.findByCode("5900000000555")?.name)
        // dwa dodatkowe takie same: wygrywa wyższy wiersz (mniejszy numer)
        val idx2 = ProductIndex(listOf(pk(8, "1", "X", "777"), pk(4, "2", "Y", "777")))
        assertEquals("Y", idx2.findByCode("777")?.name)
    }

    @Test
    fun produkt_tylko_z_kodem_dodatkowym_ma_kod() {
        assertTrue(multi[1].hasCode)
        assertFalse(pk(7, "", "BEZ KODU").hasCode)
        val idx = ProductIndex(multi + pk(7, "", "BEZ KODU"))
        assertEquals(listOf("BEZ KODU"), idx.search("", onlyNoCode = true).map { it.product.name })
    }

    @Test
    fun szukanie_po_koncowce_kodu_dodatkowego() {
        val idx = ProductIndex(multi)
        assertEquals(listOf("SOKOŁÓW PARÓWKI"), idx.search("0102").map { it.product.name })
        assertEquals(listOf("BANANY"), idx.search("00015").map { it.product.name })
        assertEquals(listOf("SOKOŁÓW PARÓWKI"), idx.search("5900000000101").map { it.product.name })
    }

    @Test
    fun zmiana_stanu_nie_gubi_kodow_dodatkowych() {
        val idx = ProductIndex(multi)
        idx.updateStock(2, "27")
        val p = idx.findByCode("5900000000102")!!
        assertEquals("27", p.stock)
        assertEquals(listOf("5900000000101", "5900000000102"), p.codes)
    }
}
