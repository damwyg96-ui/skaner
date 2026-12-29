package pl.magazyn.skaner

/**
 * Ostatnie operacje pokazywane na dole ekranu. Każda ma stan: w toku (zapis w Excelu jeszcze trwa), zrobiona, nieudana
 * albo zwykła informacja. Dzięki temu po zatwierdzeniu ilości można od razu skanować dalej, a wynik zapisu widać na liście.
 */
class RecentLog(private val max: Int = 5) {
    enum class State { INFO, PENDING, DONE, FAILED }

    class Item(val time: String, var text: String, var state: State) {
        /** Czas trwania operacji (od zatwierdzenia do odpowiedzi komputera), -1 = nie mierzono. */
        var ms: Long = -1L
    }

    private val items = ArrayList<Item>()

    val size: Int get() = items.size

    fun add(time: String, text: String, state: State = State.INFO): Item {
        val item = Item(time, text, state)
        items.add(0, item)
        while (items.size > max) items.removeAt(items.size - 1)
        return item
    }

    fun render(): String = items.joinToString("\n") { line(it) }

    /** Najnowsza operacja (na górze listy) albo null. */
    fun newest(): Item? = items.firstOrNull()

    fun hasPending(): Boolean = items.any { it.state == State.PENDING }

    companion object {
        fun line(it: Item): String {
            val mark = when (it.state) {
                State.PENDING -> "⏳"
                State.DONE -> "✔"
                State.FAILED -> "⚠"
                State.INFO -> "•"
            }
            val sb = StringBuilder()
            sb.append(mark).append(' ').append(it.time).append("  ").append(it.text)
            if (it.state == State.DONE && it.ms >= 0) sb.append("  · ").append(seconds(it.ms))
            return sb.toString()
        }

        /** 340 -> "0,3 s", 1250 -> "1,3 s". */
        fun seconds(ms: Long): String {
            val tenths = (ms + 50) / 100
            return "${tenths / 10},${tenths % 10} s"
        }
    }
}
