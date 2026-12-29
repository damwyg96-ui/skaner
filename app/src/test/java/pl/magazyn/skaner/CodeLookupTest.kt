package pl.magazyn.skaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
