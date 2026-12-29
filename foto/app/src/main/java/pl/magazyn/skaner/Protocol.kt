package pl.magazyn.skaner

import java.util.Locale

/**
 * Odpowiedź komputera (odbiornika). ok = udało się połączyć i odczytać linię odpowiedzi;
 * f = pola odpowiedzi (rozdzielone tabulatorem); error = opis błędu sieci, gdy ok = false.
 */
class Reply(val ok: Boolean, val f: List<String>, val error: String) {
    /** Pierwsze pole: OK / BUSY / ERR. */
    val kind: String? get() = f.getOrNull(0)

    /** Drugie pole: rodzaj odpowiedzi (FOUND, DONE, ...) albo treść błędu. */
    val sub: String? get() = f.getOrNull(1)

    fun isOk(sub: String): Boolean = ok && kind == "OK" && this.sub == sub
}

/** Teksty komunikatów, wspólne dla wszystkich ekranów. */
object ProtocolText {
    fun busyText(kind: String?): String = when (kind) {
        "WAITING" -> "Najpierw wpisz ilość poprzedniego produktu (kursor czeka w polu Ilość na komputerze)."
        "FOCUS" -> "Na komputerze aktywne jest inne okno niż Excel. Kliknij w Excela i spróbuj ponownie."
        else -> "Excel jest zajęty (edycja komórki albo otwarte okno dialogowe). Zamknij je i spróbuj ponownie."
    }

    fun friendlyErr(msg: String?): String {
        if (msg == null) return "Sprawdź PIN w ustawieniach."
        if (msg.startsWith("Nieznane polecenie")) return "Odbiornik na komputerze jest w starej wersji. Zainstaluj odbiornik w wersji 3."
        return msg
    }
}

/** Co wiemy o losie polecenia QTY (wpisanie ilości) - od tego zależy, czy wolno je bezpiecznie powtórzyć. */
enum class QtyOutcome {
    /** Excel potwierdził zapis. */
    DONE,

    /** Excel był zajęty i NIE wykonał polecenia (odbiornik nigdy nie zwraca "zajęty" po wpisaniu ilości) - można powtórzyć. */
    BUSY,

    /** Komputer odrzucił polecenie przed zapisem (np. brak oczekującego kodu) - nic nie zapisano. */
    REJECTED,

    /** Nie wiadomo, czy ilość trafiła do Excela (brak odpowiedzi, urwane połączenie, komunikat "sprawdź stan"). Nie powtarzać na ślepo. */
    UNSURE
}

object QtyReply {
    // Odbiornik używa tych słów, gdy ilość mogła zostać wpisana, ale nie dało się tego potwierdzić.
    private val UNSURE_MARKERS = listOf("zanim powtórzysz", "sprawdź stan produktu")

    fun classify(r: Reply): QtyOutcome {
        if (!r.ok) return QtyOutcome.UNSURE
        return when (r.kind) {
            "OK" -> if (r.sub == "DONE") QtyOutcome.DONE else QtyOutcome.UNSURE
            "BUSY" -> QtyOutcome.BUSY
            "ERR" -> {
                val t = (r.sub ?: "").lowercase(Locale.ROOT)
                if (UNSURE_MARKERS.any { t.contains(it) }) QtyOutcome.UNSURE else QtyOutcome.REJECTED
            }
            else -> QtyOutcome.UNSURE
        }
    }
}

/** Ilości na telefonie: szybkie przyciski, walidacja i zapis liczby. */
object Quantities {
    private val FRACTIONAL_UNITS = setOf("kg", "g", "l", "m", "mb")

    fun isFractional(unit: String): Boolean = unit.trim().lowercase(Locale.ROOT) in FRACTIONAL_UNITS

    /** Przyciski szybkiej ilości dla danej jednostki (to, co zwykle się dodaje). */
    fun chips(unit: String): List<String> =
        if (isFractional(unit)) listOf("0,5", "1", "2", "5", "10") else listOf("1", "2", "3", "5", "10", "12", "24")

    /** Tekst z pola (przecinek lub kropka) -> liczba albo null. */
    fun parse(text: String): Double? = text.trim().replace(',', '.').toDoubleOrNull()

    /** Liczba -> tekst do pola (przecinek, bez zbędnego ".0"). */
    fun format(q: Double): String {
        val s = if (q == Math.floor(q) && Math.abs(q) < 1e12) q.toLong().toString() else q.toString()
        return s.replace('.', ',')
    }

    /** Komunikat o błędzie ilości albo null, gdy ilość jest poprawna dla tej jednostki. */
    fun validate(raw: String, unit: String): String? {
        val q = parse(raw)
        if (q == null || q <= 0.0) return "Wpisz ilość większą od zera."
        // Excel odrzuca ułamki dla sztuk (i wyświetla okno na komputerze) - lepiej zatrzymać to już na telefonie
        if (!isFractional(unit) && q != Math.floor(q)) {
            return "Dla j.m. \"${unit.ifBlank { "szt." }}\" wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m)."
        }
        return null
    }
}

/** Sprawdzenie, czy operacja z niepewnym wynikiem trafiła do Excela, na podstawie stanu produktu przed i po. */
object StockCheck {
    enum class Verdict { APPLIED, NOT_APPLIED, DIFFERENT, UNKNOWN }

    fun parse(s: String?): Double? = s?.trim()?.replace(',', '.')?.toDoubleOrNull()

    /**
     * before = stan sprzed operacji, qty = ilość z operacji (dodatnia), remove = czy to usuwanie, current = stan teraz.
     * APPLIED: stan = przed +/- ilość; NOT_APPLIED: stan = przed; DIFFERENT: coś innego (np. ktoś zmienił ręcznie).
     */
    fun verdict(before: String?, qty: String, remove: Boolean, current: String?): Verdict {
        val b = parse(before) ?: return Verdict.UNKNOWN
        val q = parse(qty) ?: return Verdict.UNKNOWN
        val c = parse(current) ?: return Verdict.UNKNOWN
        if (q <= 0.0) return Verdict.UNKNOWN
        val after = if (remove) b - q else b + q
        return when {
            near(c, after) -> Verdict.APPLIED
            near(c, b) -> Verdict.NOT_APPLIED
            else -> Verdict.DIFFERENT
        }
    }

    private fun near(a: Double, b: Double): Boolean = Math.abs(a - b) < 1e-6
}

/** Czy zeskanowany kod to ten sam produkt, co wiersz z listy na telefonie (te same warianty EAN/UPC co w odbiorniku). */
object CodeLookup {
    /** Kody, pod którymi odbiornik szuka produktu: wpisany, a dla 12-cyfrowego także z zerem z przodu i odwrotnie. */
    fun candidates(scanned: String): List<String> {
        val c = scanned.trim()
        val out = arrayListOf(c)
        if (c.length == 12 && c.all { it in '0'..'9' }) out.add("0$c")
        if (c.length == 13 && c[0] == '0' && c.all { it in '0'..'9' }) out.add(c.substring(1))
        return out
    }

    /** Nazwy porównujemy po sprowadzeniu białych znaków do pojedynczej spacji (odbiornik czyści tabulatory i podziały linii). */
    fun sameName(a: String, b: String): Boolean = norm(a) == norm(b)

    private fun norm(s: String): String = s.trim().replace(Regex("\\s+"), " ")
}
