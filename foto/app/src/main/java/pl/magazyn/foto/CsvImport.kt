package pl.magazyn.foto

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Import listy produktów z pliku CSV zapisanego z Excela (arkusz "Baza": Plik > Zapisz jako > CSV).
 * Czysty Kotlin (bez Androida), sprawdzany zwykłymi testami jednostkowymi.
 *
 * Numer wiersza produktu = numer wiersza w Excelu (pierwsza linia pliku to wiersz 1), tak samo jak w liście z odbiornika.
 * Bezpieczeństwo: przy dodawaniu ilości i edycji odbiornik i tak sprawdza, czy wiersz w Excelu ma TĘ SAMĄ nazwę
 * co na telefonie, więc stary albo posortowany plik CSV nie zapisze ilości przy złym produkcie (dostaniesz komunikat "STALE").
 */
object CsvImport {
    class Result(
        val products: List<Product>,
        /** Linie z nazwą, ale bez rozpoznawalnego wiersza (np. powtórzony nagłówek) - tu zawsze 0 lub liczba pominiętych. */
        val skipped: Int,
        val delimiter: Char,
        val charset: String
    )

    /** Albo wynik, albo tekst błędu dla człowieka. */
    class Parsed(val result: Result?, val error: String)

    fun parse(bytes: ByteArray): Parsed {
        if (bytes.isEmpty()) return Parsed(null, "Plik jest pusty.")
        val (text, charset) = decode(bytes)
        val delim = detectDelimiter(text)
        val recs = records(text, delim)
        val headerIdx = recs.take(30).indexOfFirst { rec -> rec.any { roleOf(it) == "name" } }
        if (headerIdx < 0) {
            return Parsed(null, "Nie znalazłem nagłówka \"Nazwa produktu\". Zapisz z Excela arkusz \"Baza\" (Plik > Zapisz jako > CSV) i wybierz ten plik.")
        }
        val cols = HashMap<String, Int>()
        recs[headerIdx].forEachIndexed { i, cell -> roleOf(cell)?.let { if (it !in cols) cols[it] = i } }
        fun cell(rec: List<String>, role: String): String = cols[role]?.let { rec.getOrNull(it) }?.trim().orEmpty()
        val out = ArrayList<Product>()
        var skipped = 0
        for (i in headerIdx + 1 until recs.size) {
            val rec = recs[i]
            val name = clean(cell(rec, "name"))
            if (name.isEmpty()) continue
            if (roleOf(name) == "name") { skipped++; continue }
            out.add(
                Product(
                    row = i + 1,
                    code = clean(cell(rec, "code")),
                    name = name,
                    stock = number(cell(rec, "stock")),
                    unit = clean(cell(rec, "unit")),
                    price = number(cell(rec, "price")),
                    vat = clean(cell(rec, "vat")),
                    symbol = clean(cell(rec, "symbol")),
                    alias = clean(cell(rec, "alias")),
                    codes = ProductSync.parseCodes(clean(cell(rec, "codes")))
                )
            )
        }
        if (out.isEmpty()) return Parsed(null, "W pliku nie ma żadnych produktów pod nagłówkiem.")
        return Parsed(Result(out, skipped, delim, charset), "")
    }

    /** Rola kolumny po nagłówku (bez polskich znaków i wielkości liter) albo null. */
    internal fun roleOf(header: String): String? = when (TextFold.fold(header).trim().trimEnd('.')) {
        "nazwa produktu" -> "name"
        "kod produktu" -> "code"
        "ilosc" -> "stock"
        "j.m", "jm", "j m" -> "unit"
        "kategoria vat" -> "vat"
        "cena" -> "price"
        "symbol dostawcy" -> "symbol"
        "szukaj takze jako" -> "alias"
        "kody dodatkowe" -> "codes"
        else -> null
    }

    /** Tak samo jak Clean-Text w odbiorniku: tabulator, nowa linia i "|" -> spacja, brzegi obcięte (odbiornik porównuje nazwy dokładnie). */
    internal fun clean(s: String): String = s.replace(Regex("[\\t\\r\\n|]"), " ").trim()

    /** "12,5" -> "12.5" (tak jak w liście z komputera), spacje i twarde spacje (tysiące) usuwane. */
    internal fun number(s: String): String = s.replace("\u00A0", "").replace(" ", "").replace(',', '.')

    /** UTF-8 (z BOM albo bez); gdy plik nie jest poprawnym UTF-8 (Excel zapisał "CSV" w stronie kodowej Windows) - Windows-1250. */
    fun decode(bytes: ByteArray): Pair<String, String> {
        var start = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) start = 3
        val body = ByteBuffer.wrap(bytes, start, bytes.size - start)
        return try {
            val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            Pair(dec.decode(body).toString(), "UTF-8")
        } catch (e: CharacterCodingException) {
            Pair(String(bytes, start, bytes.size - start, Charset.forName("windows-1250")), "Windows-1250")
        }
    }

    /** Separator z pierwszej linii (nagłówka): średnik (polski Excel), tabulator albo przecinek. */
    fun detectDelimiter(text: String): Char {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return ';'
        val counts = listOf(';', '\t', ',').associateWith { d -> first.count { it == d } }
        val best = counts.maxByOrNull { it.value } ?: return ';'
        return if (best.value == 0) ';' else best.key
    }

    /** Rekordy CSV wg RFC 4180: pola w cudzysłowie mogą zawierać separator, cudzysłów ("") i znak nowej linii. */
    fun records(text: String, delimiter: Char): List<List<String>> {
        val out = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text[i + 1] == '"') { sb.append('"'); i++ } else inQuotes = false
                } else sb.append(c)
            } else when {
                c == '"' && sb.isEmpty() -> inQuotes = true
                c == delimiter -> { cur.add(sb.toString()); sb.setLength(0) }
                c == '\r' || c == '\n' -> {
                    if (c == '\r' && i + 1 < n && text[i + 1] == '\n') i++
                    cur.add(sb.toString()); sb.setLength(0)
                    out.add(cur); cur = ArrayList()
                }
                else -> sb.append(c)
            }
            i++
        }
        if (sb.isNotEmpty() || cur.isNotEmpty()) { cur.add(sb.toString()); out.add(cur) }
        return out
    }
}
