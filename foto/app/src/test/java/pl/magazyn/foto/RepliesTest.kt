package pl.magazyn.foto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepliesTest {
    private fun r(vararg f: String) = Reply(true, f.toList(), "")

    @Test
    fun selectZnaleziony() {
        val x = Replies.select(r("OK", "FOUND", "ADD", "MLEKO 1L", "12", "szt.", "3.5", "5", "34"))
        x as Replies.SelectResult.Found
        assertEquals("ADD", x.mode)
        assertEquals("MLEKO 1L", x.name)
        assertEquals("12", x.stock)
        assertEquals(34, x.row)
    }

    @Test
    fun selectZajetyNieaktualnyIBledy() {
        assertTrue(Replies.select(r("BUSY", "WAITING")) is Replies.SelectResult.Busy)
        assertTrue((Replies.select(r("BUSY", "WAITING")) as Replies.SelectResult.Busy).text.contains("Najpierw wpisz ilość"))
        val stale = Replies.select(r("OK", "STALE", "Produkt zmienił się."))
        assertEquals("Produkt zmienił się.", (stale as Replies.SelectResult.Stale).text)
        assertTrue(Replies.select(Reply(false, emptyList(), "Brak połączenia")) is Replies.SelectResult.Failed)
        assertTrue((Replies.select(r("ERR", "Nieznane polecenie SELECT")) as Replies.SelectResult.Failed).text.contains("odbiornik w wersji 3"))
    }

    @Test
    fun getProd() {
        val x = Replies.getProd(r("OK", "PRODUCT", "7", "5900000000000", "CHLEB", "4", "szt.", "3.2", "5%"))
        x as Replies.ProductResult.Ok
        assertEquals(7, x.data.row)
        assertEquals("CHLEB", x.data.name)
        assertEquals("4", x.data.stock)
        assertTrue(Replies.getProd(r("BUSY", "EXCEL")) is Replies.ProductResult.Busy)
        assertTrue(Replies.getProd(r("OK", "PRODUCT", "x")) is Replies.ProductResult.Failed)
    }

    @Test
    fun edycja() {
        val ok = Replies.edit(r("OK", "EDITED", "Zmieniono: cena")) as Replies.EditResult.Edited
        assertEquals(false, ok.unchanged)
        assertEquals(true, (Replies.edit(r("OK", "EDITED", "Bez zmian")) as Replies.EditResult.Edited).unchanged)
        assertTrue(Replies.edit(r("BUSY", "EXCEL")) is Replies.EditResult.Busy)
        assertTrue(Replies.edit(r("ERR", "Produkt w bazie zmienił się w międzyczasie.")) is Replies.EditResult.Failed)
    }

    @Test
    fun vat() {
        assertEquals(23, Replies.vatOf("23%"))
        assertEquals(8, Replies.vatOf("8,0"))
        assertEquals(0, Replies.vatOf("0"))
        assertNull(Replies.vatOf("7"))
        assertNull(Replies.vatOf("zw"))
    }

    @Test
    fun walidacjaFormularza() {
        assertNull(Replies.validateEdit("MLEKO", "szt.", "0", "3,5", 5))
        assertEquals("Wpisz nazwę produktu.", Replies.validateEdit(" ", "szt.", "1", "1", 5))
        assertEquals("Wpisz jednostkę miary (np. szt.).", Replies.validateEdit("A", "", "1", "1", 5))
        assertEquals("Ilość musi być liczbą (może być 0).", Replies.validateEdit("A", "szt.", "x", "1", 5))
        assertEquals("Ilość musi być liczbą (może być 0).", Replies.validateEdit("A", "szt.", "-1", "1", 5))
        assertEquals("Wpisz cenę netto (może być 0).", Replies.validateEdit("A", "szt.", "1", "", 5))
        assertEquals("Cena musi być liczbą (np. 4,50).", Replies.validateEdit("A", "szt.", "1", "abc", 5))
        assertEquals("Wybierz stawkę VAT.", Replies.validateEdit("A", "szt.", "1", "1", -1))
    }

    @Test
    fun poleceniaMajaUkladZgodnyZOdbiornikiem() {
        assertEquals("34\tMLEKO\t5900\tMLEKO 2\t5.5\tszt.\t5\t3.25", Replies.editPayload(34, "MLEKO", "5900", " MLEKO\t2 ", "5,5", "szt.", 5, "3,25"))
        assertEquals("34\tCHLEB  500G", Replies.selectPayload(34, "CHLEB  500G"))
        assertEquals("7\tA B", Replies.selectPayload(7, "A\tB"))
    }
}
