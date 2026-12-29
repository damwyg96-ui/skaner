package pl.magazyn.skaner

import java.text.Normalizer

/**
 * Lista produktów z Bazy (pobrana z komputera) i szukanie po niej NA TELEFONIE - bez pytania komputera o każdy znak.
 *
 * Ten plik nie zależy od Androida (czysty Kotlin), dzięki czemu jest testowany zwykłymi testami jednostkowymi
 * na wszystkich nazwach z Bazy.
 *
 * Zasady szukania (wszystkie wpisane słowa muszą pasować - kolejność dowolna, polskie znaki i wielkość liter nie mają znaczenia):
 *  - słowo wpisane = całe słowo z nazwy (najlepiej), całe słowo z 1-2 literami końcówki ("banan" -> BANANY), początek słowa,
 *    albo fragment w środku,
 *  - skróty hurtowni: "koncentrat" znajduje "KONC.", "pomidorowy" znajduje "POMID." (skrót z kropką ≥ 3 litery
 *    jest początkiem wpisanego słowa),
 *  - odmiana: "parowka" znajduje "PARÓWKI", "banan" znajduje "BANANY" (porównanie po odcięciu końcówki),
 *  - same cyfry: końcówka kodu kreskowego (np. ostatnie 4-6 cyfr; także kodu dodatkowego), symbol dostawcy albo liczba z nazwy (np. 400),
 *  - własne słowa z kolumny "Szukaj także jako".
 * Wyniki są ułożone według trafności (całe słowa i nazwa zaczynająca się od wpisanego słowa wyżej, krótsze nazwy wyżej).
 */
data class Product(
    val row: Int,
    val code: String,
    val name: String,
    val stock: String,
    val unit: String,
    val price: String,
    val vat: String,
    val symbol: String = "",
    val alias: String = "",
    /** Kody dodatkowe z kolumny K Bazy ("Kody dodatkowe", skoroszyt v22, protokół 8): inne kody kreskowe tego samego produktu. */
    val codes: List<String> = emptyList()
) {
    /** Czy produkt ma jakikolwiek kod kreskowy: główny (kolumna C) albo dodatkowy (kolumna K). */
    val hasCode: Boolean get() = code.isNotEmpty() || codes.isNotEmpty()
}

data class Hit(val product: Product, val score: Int)

/** Nowy stan z potwierdzenia komputera ("Dodano 2 szt. do: NAZWA (było 25, jest 27)"). */
object StockText {
    private val AFTER = Regex("jest (-?[0-9][0-9.,]*)\\)")

    /** Liczba z "jest ..." (przecinek zamieniony na kropkę, jak w liście z komputera); null, gdy tekst nie ma takiej końcówki. */
    fun after(confirmation: String): String? {
        val m = AFTER.findAll(confirmation).lastOrNull() ?: return null
        val s = m.groupValues[1].replace(',', '.').trimEnd('.')
        return s.ifEmpty { null }
    }
}

object TextFold {
    private val MARKS = Regex("\\p{M}+")

    /** Małe litery bez polskich znaków (ł nie rozkłada się przy normalizacji, więc osobno). */
    fun fold(s: String): String {
        val lower = s.lowercase().replace('ł', 'l').replace('đ', 'd').replace('ø', 'o')
        return MARKS.replace(Normalizer.normalize(lower, Normalizer.Form.NFD), "")
    }

    private val NON_ALNUM = Regex("[^a-z0-9]+")

    fun words(folded: String): List<String> = folded.split(NON_ALNUM).filter { it.isNotEmpty() }
}

private class Indexed(var p: Product) {
    val nameFold: String = TextFold.fold(p.name)
    val words: List<String> = TextFold.words(nameFold)
    /** Słowa rozdzielone spacjami, z interpunkcją ("3,2%", "28/30%", "0.5") - do dopasowania wpisanych liczb. */
    val spaceWords: List<String> = nameFold.split(' ').filter { it.isNotEmpty() }
    val aliasFold: String = TextFold.fold(p.alias)
    val aliasWords: List<String> = TextFold.words(aliasFold)
    val code: String = TextFold.fold(p.code)
    /** Wszystkie kody produktu (główny i dodatkowe) do szukania po cyfrach. */
    val allCodes: List<String> = (listOf(p.code) + p.codes).map { TextFold.fold(it) }.filter { it.isNotEmpty() }
    val symbol: String = TextFold.fold(p.symbol)
    /** Słowa zakończone kropką w nazwie (skróty hurtowni), np. "konc", "pomid", "kiel". */
    val dotted: Set<String> = DOTTED.findAll(nameFold).map { it.groupValues[1] }.filter { it !in NOT_ABBR }.toSet()
    val len: Int = p.name.length

    companion object {
        val DOTTED = Regex("([a-z]{3,10})\\.")
        val NOT_ABBR = setOf("szt", "sztuk", "opak", "kpl")
    }
}

class ProductIndex(products: List<Product>) {
    private val items: List<Indexed> = products.map { Indexed(it) }

    /** Kod z Bazy (dokładnie, bez zmiany wielkości liter - tak jak szuka odbiornik) -> pierwszy produkt z takim kodem. */
    private val byCode: HashMap<String, Indexed> = HashMap<String, Indexed>().also { map ->
        for (ip in items) {
            val c = ip.p.code.trim()
            if (c.isNotEmpty()) {
                val prev = map[c]
                if (prev == null || ip.p.row < prev.p.row) map[c] = ip
            }
        }
    }

    /** Kody dodatkowe (kolumna K) -> pierwszy produkt z takim kodem. Odbiornik szuka najpierw w kolumnie C, potem w K - tak samo [findByCode]. */
    private val byExtraCode: HashMap<String, Indexed> = HashMap<String, Indexed>().also { map ->
        for (ip in items) {
            for (raw in ip.p.codes) {
                val c = raw.trim()
                if (c.isEmpty()) continue
                val prev = map[c]
                if (prev == null || ip.p.row < prev.p.row) map[c] = ip
            }
        }
    }

    val size: Int get() = items.size

    /**
     * Produkt o zeskanowanym kodzie z listy na telefonie (z tymi samymi wariantami EAN/UPC co w odbiorniku) albo null.
     * Kod główny (kolumna C) ma pierwszeństwo przed kodem dodatkowym (kolumna K); przy kilku trafieniach wygrywa wiersz
     * położony wyżej w Bazie - tak samo jak po stronie komputera.
     */
    fun findByCode(scanned: String): Product? {
        val cands = CodeLookup.candidates(scanned)
        var best: Indexed? = null
        for (c in cands) {
            val ip = byCode[c] ?: continue
            if (best == null || ip.p.row < best.p.row) best = ip
        }
        if (best != null) return best.p
        for (c in cands) {
            val ip = byExtraCode[c] ?: continue
            if (best == null || ip.p.row < best.p.row) best = ip
        }
        return best?.p
    }

    /** Aktualny produkt z listy o danym numerze wiersza (ze stanem po własnych operacjach) albo null. */
    fun byRow(row: Int): Product? {
        for (ip in items) if (ip.p.row == row) return ip.p
        return null
    }

    /** Zmienia stan jednego produktu (po własnej operacji z telefonu) bez przebudowy indeksu; false = nie ma takiego wiersza. */
    fun updateStock(row: Int, stock: String): Boolean {
        for (ip in items) {
            if (ip.p.row == row) {
                ip.p = ip.p.copy(stock = stock)
                return true
            }
        }
        return false
    }

    /** Do podglądu i testów: skróty hurtowni rozpoznane w tej liście. */
    val abbreviations: List<String> get() = catalogAbbr.sorted()

    /** Skróty z kropką występujące w którejkolwiek nazwie, ale rzadko jako zwykłe słowo (nie "cebula." z przypadkowej kropki). */
    private val catalogAbbr: Set<String>

    init {
        val dottedCount = HashMap<String, Int>()
        val plainCount = HashMap<String, Int>()
        for (ip in items) {
            for (a in ip.dotted) dottedCount[a] = (dottedCount[a] ?: 0) + 1
            for (w in ip.words.toSet()) plainCount[w] = (plainCount[w] ?: 0) + 1
        }
        val out = HashSet<String>()
        for ((a, d) in dottedCount) {
            val plain = (plainCount[a] ?: 0) - d     // ile produktów ma to słowo BEZ kropki
            if (a.length in 3..8 && plain <= 4) out.add(a)
        }
        catalogAbbr = out
    }

    /**
     * Szuka produktów. [query] puste i [onlyNoCode] = wszystkie produkty bez kodu (w kolejności z Bazy).
     * Zwraca wszystkie pasujące, od najlepszego.
     */
    fun search(query: String, onlyNoCode: Boolean = false): List<Hit> {
        val tokens = tokenize(query)
        val whole = TextFold.fold(query).trim().replace(Regex("\\s+"), " ")
        if (tokens.isEmpty()) {
            if (!onlyNoCode) return emptyList()
            return items.filter { !it.p.hasCode }.map { Hit(it.p, 0) }
        }
        val hits = ArrayList<Hit>()
        for (ip in items) {
            if (onlyNoCode && ip.p.hasCode) continue
            val s = score(tokens, whole, ip)
            if (s > 0) hits.add(Hit(ip.p, s))
        }
        hits.sortWith(compareByDescending<Hit> { it.score }.thenBy { it.product.row })
        return hits
    }

    fun tokenize(query: String): List<String> =
        TextFold.fold(query).split(Regex("\\s+"))
            .map { it.trim().trimEnd('.', ',', ';', ':') }
            .filter { it.isNotEmpty() }

    // ---------------------------------------------------------------- punktacja

    private fun score(tokens: List<String>, whole: String, ip: Indexed): Int {
        var sum = 0
        var firstPos = -1
        var inOrder = true
        var lastPos = -1
        for ((i, t) in tokens.withIndex()) {
            val s = tokenScore(t, ip)
            if (s == 0) return 0                       // każde słowo musi pasować
            sum += s
            val pos = ip.nameFold.indexOf(t)
            if (i == 0) firstPos = pos
            if (pos >= 0) {
                if (pos < lastPos) inOrder = false
                lastPos = pos
            }
        }
        var bonus = 0
        if (ip.words.isNotEmpty()) {
            if (ip.words[0] == tokens[0]) bonus += 25            // nazwa zaczyna się od wpisanego słowa
            else if (ip.words[0].startsWith(tokens[0])) bonus += 8
        }
        if (tokens.size > 1 && inOrder) bonus += 15
        if (firstPos == 0) bonus += 5
        if (whole == ip.nameFold) bonus += 35                                       // wpisana cała nazwa (z kropkami)
        else if (whole.trimEnd('.', ',', ';', ':', ' ') == ip.nameFold.trimEnd('.', ',', ';', ':', ' ')) bonus += 30
        return (sum + bonus) * 10 - ip.len           // shorter name wins ties between equally good matches
    }

    private fun tokenScore(t: String, ip: Indexed): Int {
        var best = 0
        val digits = t.all { it in '0'..'9' }

        // --- kod kreskowy i symbol dostawcy (same cyfry) ---
        if (digits) {
            for (code in ip.allCodes) {
                if (code == t) best = maxOf(best, 100)
                else if (t.length >= 4 && code.endsWith(t)) best = maxOf(best, 95)
                else if (t.length == 3 && code.endsWith(t)) best = maxOf(best, 60)
                else if (t.length >= 5 && code.contains(t)) best = maxOf(best, 45)
            }
            if (ip.symbol.isNotEmpty()) {
                if (ip.symbol == t) best = maxOf(best, 100)
                else if (t.length >= 4 && ip.symbol.endsWith(t)) best = maxOf(best, 90)
                else if (t.length >= 4 && ip.symbol.contains(t)) best = maxOf(best, 45)
            }
        }

        // --- słowa nazwy ---
        for (w in ip.spaceWords) {
            if (w == t) { best = maxOf(best, 100); break }
        }
        for (w in ip.words) {
            if (w == t) { best = maxOf(best, 100); break }
            if (w.startsWith(t)) {
                // wpisane słowo + 1-2 litery końcówki ("banan" -> "BANANY", "chleb" -> "CHLEBA") to prawie całe słowo
                val inflection = t.length >= 4 && w.length - t.length <= 2 && t.all { it in 'a'..'z' }
                best = maxOf(best, if (inflection) 92 else if (t.length >= 2) 80 else 30)
            }
        }
        if (best >= 100) return best
        if (best < 40 && t.length >= 2 && ip.nameFold.contains(t)) best = 40        // fragment w środku słowa / ponad granicą słów
        if (t.length == 1 && ip.nameFold.contains(t)) best = maxOf(best, 10)

        // --- własne słowa (Szukaj także jako) ---
        if (ip.aliasFold.isNotEmpty()) {
            for (w in ip.aliasWords) {
                if (w == t) { best = maxOf(best, 90); break }
                if (w.startsWith(t) && t.length >= 2) best = maxOf(best, 70)
            }
            if (best < 35 && t.length >= 2 && ip.aliasFold.contains(t)) best = 35
        }
        if (best >= 80) return best

        // --- skróty hurtowni: wpisane "koncentrat" pasuje do "KONC." ---
        val letters = t.all { it in 'a'..'z' }        // skróty i odmiana tylko dla zwykłych słów (nie dla np. "uniwers.konwalia")
        if (letters && t.length >= 4) {
            for (a in ip.dotted) if (t.length > a.length && t.startsWith(a)) { best = maxOf(best, 60); break }
            if (best < 50) {
                for (w in ip.words) {
                    if (w.length >= 3 && w.length < t.length && t.startsWith(w) && w in catalogAbbr) { best = maxOf(best, 50); break }
                }
            }
        }

        // --- odmiana: "parowka" -> "parowki", "bananow" -> "banany" (wspólny początek bez końcówki) ---
        if (best < 45 && letters && t.length >= 5) {
            val stem = t.dropLast(if (t.length >= 7) 2 else 1)
            if (stem.length >= 4) {
                for (w in ip.words) if (w.startsWith(stem)) { best = maxOf(best, 45); break }
            }
        }
        return best
    }
}
