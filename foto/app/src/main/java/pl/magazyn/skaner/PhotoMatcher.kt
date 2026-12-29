package pl.magazyn.skaner

import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Dopasowanie napisów odczytanych z opakowania (OCR) do nazw produktów z Bazy.
 *
 * Ten plik nie zależy od Androida (czysty Kotlin), dzięki czemu jest sprawdzany zwykłymi testami jednostkowymi.
 *
 * Jak to działa (w skrócie):
 *  - napisy z obrazu dzielimy na słowa (bez polskich znaków i wielkości liter) oraz na gramatury ("400 g", "0,5 l", "33cl"),
 *  - słowom przypisujemy wagę: duże napisy (marka, nazwa z przodu opakowania) liczą się w pełni, drobny druk (skład, adresy) tylko w części,
 *  - dla każdego produktu liczymy, jaka część jego "ważnych" słów (rzadkie słowa, np. marka, ważą więcej niż pospolite) znalazła się w napisach;
 *    skróty hurtowni ("PRZYPR.", "KURCZ.") pasują do pełnych słów, drobne literówki OCR (jedna pomyłka) są tolerowane,
 *  - pasująca gramatura podbija wynik, niepasująca (gdy w ogóle ją odczytano) obniża,
 *  - na końcu sprawdzamy, jaka część dużych napisów z opakowania "tłumaczy" produkt: krótkie, ogólne nazwy ("MLEKO", "SAŁATA")
 *    nie wygrywają z produktem, który wyjaśnia więcej z tego, co widać.
 * Wynik to tylko PROPOZYCJA do wyboru przez człowieka; aplikacja niczego nie zapisuje sama.
 */

/** Jedna linia tekstu odczytana z obrazu i wysokość jej znaków w pikselach (0 = nieznana). */
data class OcrLine(val text: String, val height: Float)

/** Gramatura sprowadzona do gramów ('g') albo mililitrów ('m'), w dziesiątych częściach (0,5 l = 5000). */
data class Qty(val unit: Char, val tenths: Long)

/** Co widać na obrazie: słowa z wagami (0..1) i odczytane gramatury. */
class Evidence(val words: Map<String, Double>, val quantities: Set<Qty>) {
    val isEmpty: Boolean get() = words.isEmpty() && quantities.isEmpty()

    companion object {
        val EMPTY = Evidence(emptyMap(), emptySet())
    }
}

object OcrText {
    private val WORD = Regex("[a-z]{2,}")
    private val QTY = Regex("""(\d+(?:[.,]\d+)?)\s*(kg|dag|gramow|gramy|gram|gr|g|ml|cl|litrow|litra|litr|l)\b""")

    /** Słowa, które nie mówią nic o produkcie (jednostki, opakowanie, kaucja, spójniki) - pomijane po obu stronach. */
    val STOP: Set<String> = setOf(
        "ml", "kg", "cl", "dag", "gr", "lt", "gram", "gramow", "litr", "litra", "litrow",
        "drs", "puszka", "puszki", "tacka", "luz", "zgrzewka", "szklana", "szklanka", "karton", "top", "bc", "fam",
        "firmowy", "firmowa", "szt", "op", "opak", "kpl", "sztuk", "pet", "but", "butelka", "kaucja", "kaucji", "zpt", "ex",
        "na", "do", "ze", "po", "bez", "dla", "od", "oraz", "smaku", "smak", "sm", "importowany", "import"
    )

    /** Mała litera bez polskich znaków (tak samo jak w szukaniu produktów). */
    fun fold(s: String): String = TextFold.fold(s)

    fun words(folded: String): List<String> = WORD.findAll(folded).map { it.value }.toList()

    fun quantities(folded: String): List<Qty> {
        val out = ArrayList<Qty>()
        for (m in QTY.findAll(folded)) {
            val v = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: continue
            val unit = m.groupValues[2]
            val q = when (unit) {
                "kg" -> Qty('g', (v * 10000).roundToLong())
                "dag" -> Qty('g', (v * 100).roundToLong())
                "g", "gr", "gram", "gramy", "gramow" -> Qty('g', (v * 10).roundToLong())
                "ml" -> Qty('m', (v * 10).roundToLong())
                "cl" -> Qty('m', (v * 100).roundToLong())
                else -> Qty('m', (v * 10000).roundToLong())   // litr, litra, litrow, l
            }
            out.add(q)
        }
        return out
    }

    /** Odcina końcówkę fleksyjną (żeby "parówki" i "parówek" były tym samym słowem); krótkie słowa zostają. */
    fun stem(w: String): String {
        for (suf in SUFFIXES) {
            if (w.length - suf.length >= 4 && w.endsWith(suf)) return w.substring(0, w.length - suf.length)
        }
        return w
    }

    private val SUFFIXES = listOf(
        "ami", "ach", "owi", "ego", "emu", "ych", "ich", "ymi", "imi", "ow", "ie", "ek", "ki", "ka", "ke", "ce",
        "y", "i", "a", "e", "u", "o", "ym", "em", "om"
    )

    /** Wysokość, od której linia jest "duża" (60% wysokości trzeciej najwyższej linii); poniżej tego linia to drobny druk. */
    private const val BIG_RATIO = 0.6f
    private const val SMALL_WEIGHT = 0.3

    /** Z linii odczytanych z obrazu robi dowody: słowa z wagami i gramatury. */
    fun evidence(lines: List<OcrLine>): Evidence {
        if (lines.isEmpty()) return Evidence.EMPTY
        val heights = lines.map { it.height }.filter { it > 0f }.sortedDescending()
        val ref = if (heights.isEmpty()) 0f else heights[min(2, heights.size - 1)]
        val words = HashMap<String, Double>()
        val sb = StringBuilder()
        for (line in lines) {
            val folded = fold(line.text)
            sb.append(folded).append(' ')
            val w = if (ref <= 0f || line.height <= 0f || line.height >= BIG_RATIO * ref) 1.0 else SMALL_WEIGHT
            for (word in words(folded)) {
                if (word in STOP) continue
                val prev = words[word]
                if (prev == null || w > prev) words[word] = w
            }
        }
        return Evidence(words, quantities(sb.toString()).toSet())
    }
}

/**
 * Okno kilku ostatnich klatek podglądu na żywo: słowa i gramatury widoczne tylko na jednej klatce (zwykle błędy OCR)
 * liczą się w połowie, widoczne na co najmniej dwóch - w pełni. Dzięki temu lista propozycji nie "skacze".
 */
class EvidenceWindow(private val size: Int = 5) {
    private val frames = ArrayDeque<Evidence>()

    val frameCount: Int get() = frames.size

    fun add(e: Evidence) {
        frames.addLast(e)
        while (frames.size > size) frames.removeFirst()
    }

    fun clear() {
        frames.clear()
    }

    fun combined(): Evidence {
        if (frames.isEmpty()) return Evidence.EMPTY
        if (frames.size == 1) return frames.first()
        val count = HashMap<String, Int>()
        val best = HashMap<String, Double>()
        val qcount = HashMap<Qty, Int>()
        for (f in frames) {
            for ((w, x) in f.words) {
                count[w] = (count[w] ?: 0) + 1
                val prev = best[w]
                if (prev == null || x > prev) best[w] = x
            }
            for (q in f.quantities) qcount[q] = (qcount[q] ?: 0) + 1
        }
        val words = HashMap<String, Double>()
        for ((w, x) in best) words[w] = if ((count[w] ?: 0) >= 2) x else x * 0.5
        val qs = qcount.filter { it.value >= 2 }.keys
        return Evidence(words, qs)
    }
}

data class PhotoMatch(val product: Product, val score: Double) {
    /** 3 = bardzo prawdopodobne, 2 = możliwe, 1 = słabe dopasowanie. */
    val level: Int get() = if (score >= 0.80) 3 else if (score >= 0.55) 2 else 1
}

class PhotoMatcher(products: List<Product>) {
    private class Item(
        val p: Product,
        val tokens: List<String>,
        val tokenSet: Set<String>,
        val stemSet: Set<String>,
        val dotted: Set<String>,
        val qtys: List<Qty>
    )

    private val items: List<Item>
    private val df = HashMap<String, Int>()
    private val n: Int

    init {
        val dottedRe = Regex("([a-z]{3,10})\\.")
        val list = ArrayList<Item>(products.size)
        for (p in products) {
            val f = OcrText.fold(p.name)
            val toks = OcrText.words(f).filter { it !in OcrText.STOP }.distinct()
            val dotted = dottedRe.findAll(f).map { it.groupValues[1] }.toSet()
            val stems = toks.map { OcrText.stem(it) }.toSet()
            for (s in stems) df[s] = (df[s] ?: 0) + 1
            list.add(Item(p, toks, toks.toSet(), stems, dotted, OcrText.quantities(f)))
        }
        items = list
        n = products.size
    }

    val size: Int get() = n

    private fun idf(token: String): Double = ln((n + 1.0) / ((df[OcrText.stem(token)] ?: 0) + 1.0)) + 0.5

    /** Wszystkie produkty z wynikiem >= [minScore], od najlepszego (ten sam wiersz Bazy rozstrzyga remisy). */
    fun match(ev: Evidence, minScore: Double = 0.0): List<PhotoMatch> {
        if (ev.words.isEmpty()) return emptyList()
        val ow = ev.words
        val owStems = HashMap<String, Double>()
        for ((x, wx) in ow) {
            val s = OcrText.stem(x)
            val prev = owStems[s]
            if (prev == null || wx > prev) owStems[s] = wx
        }
        val strong = ow.filter { it.key.length >= 3 && it.value >= 0.7 }.keys.toList()
        val strongIdf = strong.associateWith { idf(it) }
        val res = ArrayList<PhotoMatch>()
        for (item in items) {
            if (item.tokens.isEmpty()) continue
            var tot = 0.0
            var got = 0.0
            for (t in item.tokens) {
                val wt = idf(t)
                tot += wt
                got += wt * tokenMatch(t, item, ow, owStems)
            }
            var sc = got / tot
            // jaka część dużych napisów z opakowania tłumaczy ten produkt
            var num = 0.0
            var den = 0.0
            for (x in strong) {
                val wx = strongIdf[x] ?: 0.0
                den += wx
                if (x in item.tokenSet || OcrText.stem(x) in item.stemSet || item.tokens.any { t -> t.length >= 3 && x.startsWith(t) && t.startsWith(x.take(4)) }) num += wx
            }
            val r = if (den > 0.0) num / den else 1.0
            sc *= (1 - REVERSE_WEIGHT) + REVERSE_WEIGHT * r
            if (item.qtys.isNotEmpty() && ev.quantities.isNotEmpty()) {
                sc = if (item.qtys.any { q -> q in ev.quantities }) min(1.0, sc * 1.12) else sc * 0.85
            }
            if (sc >= minScore && sc > 0.0) res.add(PhotoMatch(item.p, sc))
        }
        res.sortWith(compareByDescending<PhotoMatch> { it.score }.thenBy { it.product.row })
        return res
    }

    /** Propozycje dla człowieka: do [limit] najlepszych, bez bardzo słabych i bez tych, które odstają od najlepszego. */
    fun suggest(ev: Evidence, limit: Int = 8): List<PhotoMatch> {
        val all = match(ev, SUGGEST_MIN)
        if (all.isEmpty()) return all
        val top = all[0].score
        return all.filter { it.score >= top * SUGGEST_RELATIVE }.take(limit)
    }

    /** Jak mocno słowo produktu [t] pasuje do tego, co widać (0..1, razy waga napisu). */
    private fun tokenMatch(t: String, item: Item, ow: Map<String, Double>, owStems: Map<String, Double>): Double {
        ow[t]?.let { return it }
        owStems[OcrText.stem(t)]?.let { return it }
        // skrót hurtowni ("PRZYPR." -> "przyprawa"): słowo z napisu zaczyna się od słowa z nazwy
        if (t.length >= 3 && (t in item.dotted || t.length >= 4)) {
            var best = 0.0
            for ((x, wx) in ow) {
                if (x.startsWith(t) && (t in item.dotted || x.length <= t.length + 4)) best = maxOf(best, 0.9 * wx)
            }
            if (best > 0.0) return best
        }
        // napis zlany w jedno słowo ("CocaCola" zawiera "coca" i "cola")
        if (t.length >= 4) {
            var best = 0.0
            for ((x, wx) in ow) if (x.length >= 8 && x.contains(t)) best = maxOf(best, 0.7 * wx)
            if (best > 0.0) return best
        }
        // jedna literówka OCR (dla dłuższych słów dwie)
        if (t.length >= 5) {
            val maxD = if (t.length < 9) 1 else 2
            var best = 0.0
            for ((x, wx) in ow) if (withinDistance(t, x, maxD)) best = maxOf(best, 0.8 * wx)
            if (best > 0.0) return best
        }
        return 0.0
    }

    companion object {
        private const val REVERSE_WEIGHT = 0.35
        private const val SUGGEST_MIN = 0.30
        private const val SUGGEST_RELATIVE = 0.50

        /** Czy odległość edycyjna (wstawienie, usunięcie, zamiana litery) między [a] i [b] jest <= [maxD]. */
        fun withinDistance(a: String, b: String, maxD: Int): Boolean {
            if (kotlin.math.abs(a.length - b.length) > maxD) return false
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                }
                val tmp = prev
                prev = cur
                cur = tmp
            }
            return prev[b.length] <= maxD
        }
    }
}


/**
 * Które miejsce obrazu z kamery widać w oknie podglądu. Analiza czyta napisy tylko stamtąd, więc "co widzisz, to jest czytane"
 * (napisy z części obrazu schowanej pod listą propozycji nie wpływają na wynik).
 */
object PhotoRegion {
    class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
    }

    /**
     * [imgW] x [imgH] - obraz z kamery po obrocie (tak jak go widzi człowiek); widok podglądu [viewW] x [viewH] pokazuje go
     * skalą "wypełnij i wyśrodkuj" (FILL_CENTER), a okno z aparatem to górne [windowH] pikseli widoku.
     * Zwraca prostokąt w pikselach obrazu albo null, gdy rozmiary są nieznane (wtedy nie filtrujemy).
     */
    fun visible(imgW: Int, imgH: Int, viewW: Int, viewH: Int, windowH: Int): Rect? {
        if (imgW <= 0 || imgH <= 0 || viewW <= 0 || viewH <= 0 || windowH <= 0) return null
        val scale = maxOf(viewW.toFloat() / imgW, viewH.toFloat() / imgH)
        val ox = (viewW - imgW * scale) / 2f
        val oy = (viewH - imgH * scale) / 2f
        val left = maxOf(0f, (0f - ox) / scale)
        val right = minOf(imgW.toFloat(), (viewW - ox) / scale)
        val top = maxOf(0f, (0f - oy) / scale)
        val bottom = minOf(imgH.toFloat(), (minOf(windowH, viewH) - oy) / scale)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }
}

/**
 * Przytrzymuje ostatnią dobrą listę propozycji, żeby nie znikała, gdy produkt wyjdzie z kadru (np. przy dotykaniu ekranu
 * ręka z telefonem się rusza). Nowy wynik zastępuje listę dopiero wtedy, gdy:
 *  - to ten sam produkt na górze (lista się odświeża), albo
 *  - na liście było tylko słabe dopasowanie (nic dobrego do przytrzymania), albo
 *  - aparat wyraźnie zobaczył INNY produkt: wynik co najmniej "możliwe" (>= 0,55) i wyraźnie lepszy niż poprzedni produkt
 *    w nowych napisach (o co najmniej 0,10).
 * Gdy nowy odczyt jest pusty albo słabszy, lista zostaje, a [held] = true (aplikacja pokazuje wtedy, że to stary odczyt).
 */
class PhotoHold {
    var shown: List<PhotoMatch> = emptyList()
        private set

    /** true = na ekranie jest stary odczyt: aparat nie widzi teraz niczego pewnego. */
    var held: Boolean = false
        private set

    fun reset() {
        shown = emptyList()
        held = false
    }

    /** Oznacza, że aktualne napisy są puste (aparat nic nie czyta); lista, jeśli jest, zostaje. */
    fun markEmpty() {
        if (shown.isNotEmpty()) held = true
    }

    /** [fresh] - propozycje z aktualnych napisów, od najlepszej. Zwraca true, gdy lista do pokazania się zmieniła. */
    fun update(fresh: List<PhotoMatch>): Boolean {
        if (fresh.isEmpty()) {
            markEmpty()
            return false
        }
        val old = shown
        if (old.isEmpty()) {
            shown = fresh
            held = false
            return true
        }
        val oldTop = old[0]
        val newTop = fresh[0]
        val replace: Boolean = if (newTop.product.row == oldTop.product.row) {
            // ten sam produkt: odświeżamy, chyba że odczyt wyraźnie się pogorszył (produkt wychodzi z kadru)
            newTop.score >= oldTop.score - DEGRADE
        } else if (oldTop.score < GOOD) {
            true
        } else {
            val oldNow = fresh.firstOrNull { it.product.row == oldTop.product.row }?.score ?: 0.0
            newTop.score >= GOOD && newTop.score >= oldNow + MARGIN
        }
        if (!replace) {
            held = true
            return false
        }
        shown = fresh
        held = false
        return true
    }

    companion object {
        const val GOOD = 0.55
        const val MARGIN = 0.10
        const val DEGRADE = 0.15
    }
}
