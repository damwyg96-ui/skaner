package pl.magazyn.skaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private fun reply(vararg f: String) = Reply(true, f.toList(), "")
    private val noAnswer = Reply(false, emptyList(), "Komputer nie odpowiedział na czas.")

    // ---------------------------------------------------------------- wynik QTY

    @Test
    fun qty_potwierdzone_to_DONE() {
        assertEquals(QtyOutcome.DONE, QtyReply.classify(reply("OK", "DONE", "Dodano 2 szt. do: X (było 25, jest 27)")))
    }

    @Test
    fun qty_excel_zajety_to_BUSY_i_mozna_powtorzyc() {
        assertEquals(QtyOutcome.BUSY, QtyReply.classify(reply("BUSY", "EXCEL")))
    }

    @Test
    fun qty_brak_odpowiedzi_to_UNSURE_bo_operacja_mogla_sie_wykonac() {
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(noAnswer))
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(Reply(false, emptyList(), "Komputer zamknął połączenie bez odpowiedzi.")))
    }

    @Test
    fun qty_blad_z_prosba_o_sprawdzenie_stanu_to_UNSURE() {
        val t1 = "Nie udało się potwierdzić zapisu ilości (Excel nie odpowiedział). Sprawdź stan produktu na komputerze, zanim powtórzysz operację."
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(reply("ERR", t1)))
    }

    @Test
    fun qty_zwykle_odrzucenie_to_REJECTED() {
        assertEquals(QtyOutcome.REJECTED, QtyReply.classify(reply("ERR", "Najpierw zeskanuj kod produktu.")))
        assertEquals(QtyOutcome.REJECTED, QtyReply.classify(reply("ERR", "Excel nie przyjął ilości. Sprawdź komunikat na komputerze.")))
        assertEquals(QtyOutcome.REJECTED, QtyReply.classify(reply("ERR", "Nieprawidłowa ilość.")))
    }

    @Test
    fun qty_nieznana_odpowiedz_to_UNSURE() {
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(reply("OK", "COSINNEGO")))
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(reply("???")))
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(Reply(true, listOf(""), "")))
    }

    // ---------------------------------------------------------------- ilości

    @Test
    fun szybkie_ilosci_zaleza_od_jednostki() {
        assertEquals(listOf("1", "2", "3", "5", "10", "12", "24"), Quantities.chips("szt."))
        assertEquals(listOf("0,5", "1", "2", "5", "10"), Quantities.chips("kg"))
        assertEquals(listOf("0,5", "1", "2", "5", "10"), Quantities.chips(" KG "))
    }

    @Test
    fun ulamki_tylko_dla_miar_ulamkowych() {
        assertNull(Quantities.validate("1,5", "kg"))
        assertNull(Quantities.validate("0.5", "l"))
        assertNull(Quantities.validate("3", "szt."))
        assertEquals("Dla j.m. \"szt.\" wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m).", Quantities.validate("1,5", "szt."))
        assertEquals("Dla j.m. \"op.\" wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m).", Quantities.validate("2.5", "op."))
        assertEquals("Dla j.m. \"szt.\" wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m).", Quantities.validate("2.5", ""))
    }

    @Test
    fun ilosc_musi_byc_dodatnia_liczba() {
        assertEquals("Wpisz ilość większą od zera.", Quantities.validate("0", "szt."))
        assertEquals("Wpisz ilość większą od zera.", Quantities.validate("-2", "szt."))
        assertEquals("Wpisz ilość większą od zera.", Quantities.validate("", "szt."))
        assertEquals("Wpisz ilość większą od zera.", Quantities.validate("abc", "kg"))
    }

    @Test
    fun ilosc_do_pola_i_z_pola() {
        assertEquals("2", Quantities.format(2.0))
        assertEquals("0,5", Quantities.format(0.5))
        assertEquals("12,25", Quantities.format(12.25))
        assertEquals(1.5, Quantities.parse("1,5")!!, 0.0)
        assertEquals(1.5, Quantities.parse(" 1.5 ")!!, 0.0)
        assertNull(Quantities.parse("x"))
    }

    // ---------------------------------------------------------------- sprawdzenie stanu po niepewnej operacji

    @Test
    fun stan_po_dodaniu_to_zapisane() {
        assertEquals(StockCheck.Verdict.APPLIED, StockCheck.verdict("25", "2", false, "27"))
        assertEquals(StockCheck.Verdict.APPLIED, StockCheck.verdict("25", "2", false, "27.0"))
        assertEquals(StockCheck.Verdict.APPLIED, StockCheck.verdict("1,5", "0,5", false, "2"))
    }

    @Test
    fun stan_po_usunieciu_to_zapisane() {
        assertEquals(StockCheck.Verdict.APPLIED, StockCheck.verdict("25", "5", true, "20"))
        assertEquals(StockCheck.Verdict.APPLIED, StockCheck.verdict("2", "5", true, "-3"))
    }

    @Test
    fun stan_bez_zmiany_to_niezapisane() {
        assertEquals(StockCheck.Verdict.NOT_APPLIED, StockCheck.verdict("25", "2", false, "25"))
        assertEquals(StockCheck.Verdict.NOT_APPLIED, StockCheck.verdict("25", "5", true, "25,0"))
    }

    @Test
    fun inny_stan_to_nie_wiadomo_i_nie_wolno_powtarzac() {
        assertEquals(StockCheck.Verdict.DIFFERENT, StockCheck.verdict("25", "2", false, "30"))
        // dodanie 2 i usunięcie 2 dają ten sam wynik tylko dla "przed" - sprawdzamy, że nie mylimy kierunku
        assertEquals(StockCheck.Verdict.DIFFERENT, StockCheck.verdict("25", "2", true, "27"))
        assertEquals(StockCheck.Verdict.DIFFERENT, StockCheck.verdict("25", "2", false, "23"))
    }

    @Test
    fun brak_danych_to_unknown() {
        assertEquals(StockCheck.Verdict.UNKNOWN, StockCheck.verdict(null, "2", false, "27"))
        assertEquals(StockCheck.Verdict.UNKNOWN, StockCheck.verdict("25", "x", false, "27"))
        assertEquals(StockCheck.Verdict.UNKNOWN, StockCheck.verdict("25", "2", false, null))
        assertEquals(StockCheck.Verdict.UNKNOWN, StockCheck.verdict("25", "0", false, "25"))
    }

    // ---------------------------------------------------------------- kod / nazwa

    @Test
    fun warianty_kodu_jak_w_odbiorniku() {
        assertEquals(listOf("5900000000017"), CodeLookup.candidates("5900000000017"))
        assertEquals(listOf("012345678905", "0012345678905"), CodeLookup.candidates("012345678905"))
        assertEquals(listOf("0012345678905", "012345678905"), CodeLookup.candidates("0012345678905"))
        assertEquals(listOf("ABC-12"), CodeLookup.candidates(" ABC-12 "))
        assertEquals(listOf("40123455"), CodeLookup.candidates("40123455"))
    }

    @Test
    fun ta_sama_nazwa_mimo_bialych_znakow() {
        assertTrue(CodeLookup.sameName("SOKOŁÓW PARÓWKI", "SOKOŁÓW PARÓWKI"))
        assertTrue(CodeLookup.sameName("SOKOŁÓW  PARÓWKI ", "SOKOŁÓW PARÓWKI"))
        assertTrue(CodeLookup.sameName("MLEKO\t3,2%", "MLEKO 3,2%"))
        assertFalse(CodeLookup.sameName("SOKOŁÓW PARÓWKI", "SOKOŁÓW PARÓWKI EKSTRA"))
        assertFalse(CodeLookup.sameName("mleko", "MLEKO"))
    }

    // ---------------------------------------------------------------- ostatnie operacje

    @Test
    fun lista_operacji_ze_stanami_i_czasem() {
        val log = RecentLog(3)
        val a = log.add("12:01", "Mleko 3 szt. - zapisuję…", RecentLog.State.PENDING)
        assertTrue(log.hasPending())
        assertEquals("⏳ 12:01  Mleko 3 szt. - zapisuję…", log.render())
        a.text = "Dodano 3 szt. do: MLEKO (było 5, jest 8)"
        a.state = RecentLog.State.DONE
        a.ms = 340
        assertFalse(log.hasPending())
        assertEquals("✔ 12:01  Dodano 3 szt. do: MLEKO (było 5, jest 8)  · 0,3 s", log.render())
        log.add("12:02", "Nie zapisano: Chleb", RecentLog.State.FAILED)
        log.add("12:03", "Zeskanowano", RecentLog.State.INFO)
        log.add("12:04", "Cztery", RecentLog.State.INFO)
        assertEquals(3, log.size)
        val lines = log.render().split("\n")
        assertEquals("• 12:04  Cztery", lines[0])
        assertEquals("• 12:03  Zeskanowano", lines[1])
        assertEquals("⚠ 12:02  Nie zapisano: Chleb", lines[2])
    }

    @Test
    fun sekundy_zaokraglone_do_dziesiatych() {
        assertEquals("0,0 s", RecentLog.seconds(10))
        assertEquals("0,3 s", RecentLog.seconds(340))
        assertEquals("1,3 s", RecentLog.seconds(1250))
        assertEquals("12,0 s", RecentLog.seconds(12000))
    }

    @Test
    fun statystyka_czasow() {
        val s = LatencyStats(3)
        assertEquals("", s.summary())
        s.add("SCAN", 100)
        s.add("SCAN", 300)
        s.add("PING", 50)
        assertEquals(200L, s.average("SCAN"))
        assertEquals("SCAN 200 ms (z 2)  ·  PING 50 ms (z 1)", s.summary())
        s.add("SCAN", 500)
        s.add("SCAN", 700)   // okno 3: zostają 300, 500, 700
        assertEquals(500L, s.average("SCAN"))
        assertEquals(3, s.count("SCAN"))
        assertNull(s.average("QTY"))
        assertNotNull(s.average("PING"))
    }
}
