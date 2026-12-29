package pl.magazyn.skaner

/**
 * Poprawa obrazu przed odczytem napisów (czysty Kotlin, działa na tablicy pikseli ARGB, więc testuje się zwykłymi testami).
 *
 * Kolorowe litery na kolorowym tle często mają podobną jasność, więc w zwykłym obrazie (i w skali szarości) prawie nie widać
 * różnicy między literą a tłem. Kanał koloru (czerwony, zielony albo niebieski), w którym litera i tło różnią się najmocniej,
 * daje wtedy czytelny, czarno-biały obraz. Drugi wariant to skala szarości z rozciągniętym kontrastem (blade, wyblakłe napisy).
 */
object ImageEnhance {
    /** Pomija skrajne 1% najciemniejszych i najjaśniejszych pikseli, żeby pojedyncze plamy nie psuły rozciągnięcia. */
    private const val CLIP = 0.01

    private fun channel(px: Int, ch: Int): Int = when (ch) {
        0 -> (px shr 16) and 0xFF
        1 -> (px shr 8) and 0xFF
        else -> px and 0xFF
    }

    private fun luma(px: Int): Int {
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    /** Zakres jasności (po odcięciu skrajnych 1%) w tablicy wartości 0..255. */
    private fun range(values: IntArray): IntArray {
        val hist = IntArray(256)
        for (v in values) hist[v]++
        val cut = (values.size * CLIP).toInt()
        var lo = 0
        var acc = 0
        while (lo < 255) {
            acc += hist[lo]
            if (acc > cut) break
            lo++
        }
        var hi = 255
        acc = 0
        while (hi > 0) {
            acc += hist[hi]
            if (acc > cut) break
            hi--
        }
        return intArrayOf(lo, hi)
    }

    private fun toGrayPixels(values: IntArray, lo: Int, hi: Int): IntArray {
        val out = IntArray(values.size)
        val span = hi - lo
        for (i in values.indices) {
            val g = if (span <= 0) values[i] else ((values[i] - lo) * 255 / span).coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return out
    }

    /** Rozstęp jasności kanału [ch] (0 = R, 1 = G, 2 = B): im większy, tym wyraźniejsza różnica między literą a tłem. */
    fun channelSpread(px: IntArray, ch: Int): Int {
        if (px.isEmpty()) return 0
        val r = range(IntArray(px.size) { channel(px[it], ch) })
        return r[1] - r[0]
    }

    /** Numer kanału (0 = R, 1 = G, 2 = B) o największym rozstępie jasności. */
    fun bestChannelIndex(px: IntArray): Int {
        var best = 0
        var bestSpread = -1
        for (ch in 0..2) {
            val s = channelSpread(px, ch)
            if (s > bestSpread) {
                bestSpread = s
                best = ch
            }
        }
        return best
    }

    /** Skala szarości z rozciągniętym kontrastem. */
    fun stretchedGray(px: IntArray): IntArray {
        val values = IntArray(px.size) { luma(px[it]) }
        val r = range(values)
        return toGrayPixels(values, r[0], r[1])
    }

    /** Obraz z jednego kanału koloru (tego o największym kontraście) rozciągnięty do pełnej skali. */
    fun bestChannel(px: IntArray): IntArray {
        val ch = bestChannelIndex(px)
        val values = IntArray(px.size) { channel(px[it], ch) }
        val r = range(values)
        return toGrayPixels(values, r[0], r[1])
    }

    /** Odległość jasności między literą a tłem w obrazie wynikowym (do testów): rozstęp jasności po obcięciu 1%. */
    fun spread(px: IntArray): Int {
        if (px.isEmpty()) return 0
        val r = range(IntArray(px.size) { luma(px[it]) })
        return r[1] - r[0]
    }
}

/** Łączenie linii odczytanych z kilku wariantów tego samego obrazu. */
object OcrMerge {
    /** Ta sama linia (po złożeniu wielkości liter i polskich znaków) z różnych wariantów liczy się raz, z największą wysokością. */
    fun merge(lines: List<OcrLine>): List<OcrLine> {
        val order = ArrayList<String>()
        val best = HashMap<String, OcrLine>()
        for (l in lines) {
            val key = OcrText.fold(l.text).trim()
            if (key.isEmpty()) continue
            val prev = best[key]
            if (prev == null) {
                order.add(key)
                best[key] = l
            } else if (l.height > prev.height) {
                best[key] = l
            }
        }
        return order.map { best.getValue(it) }
    }
}
