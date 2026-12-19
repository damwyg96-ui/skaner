package pl.magazyn.skaner

import java.io.File

/**
 * Pobieranie listy produktów z komputera porcjami (polecenie LISTALL) i zapis kopii na telefonie.
 * Czysty Kotlin (bez Androida), żeby dało się to sprawdzić zwykłymi testami jednostkowymi.
 *
 * Odpowiedź komputera (jedna linia, pola rozdzielone tabulatorem):
 *   OK, PLIST, od_wiersza, następny_wiersz (0 = to była ostatnia porcja), ile_produktów,
 *   potem dla każdego produktu 9 pól: wiersz, kod, nazwa, stan, j.m., cena, VAT, symbol dostawcy, "szukaj także jako"
 */
object ProductSync {
    const val FIELDS = 9
    private const val HEADER = 5

    class Chunk(val from: Int, val next: Int, val products: List<Product>)

    /** Zwraca null, gdy odpowiedź jest uszkodzona (liczba pól nie zgadza się z zapowiedzianą liczbą produktów). */
    fun parseChunk(f: List<String>): Chunk? {
        if (f.getOrNull(0) != "OK" || f.getOrNull(1) != "PLIST") return null
        val from = f.getOrNull(2)?.toIntOrNull() ?: return null
        val next = f.getOrNull(3)?.toIntOrNull() ?: return null
        val count = f.getOrNull(4)?.toIntOrNull() ?: return null
        if (count < 0 || f.size != HEADER + count * FIELDS) return null
        val list = ArrayList<Product>(count)
        for (i in 0 until count) {
            val p = parseProduct(f, HEADER + i * FIELDS) ?: return null
            list.add(p)
        }
        return Chunk(from, next, list)
    }

    private fun parseProduct(f: List<String>, at: Int): Product? {
        val row = f[at].toIntOrNull() ?: return null
        if (row < 2) return null
        return Product(
            row = row,
            code = f[at + 1],
            name = f[at + 2],
            stock = f[at + 3],
            unit = f[at + 4],
            price = f[at + 5],
            vat = f[at + 6],
            symbol = f[at + 7],
            alias = f[at + 8]
        )
    }

    /** Składa porcje w jedną listę; odrzuca powtórzone wiersze (zostaje pierwsze wystąpienie). */
    fun merge(chunks: List<Chunk>): List<Product> {
        val seen = HashSet<Int>()
        val out = ArrayList<Product>()
        for (c in chunks) for (p in c.products) if (seen.add(p.row)) out.add(p)
        return out
    }

    // ------------------------------------------------------------------ kopia na telefonie

    private fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    fun serialize(list: List<Product>): String {
        val sb = StringBuilder()
        for (p in list) {
            sb.append(p.row).append('\t').append(clean(p.code)).append('\t').append(clean(p.name)).append('\t')
                .append(clean(p.stock)).append('\t').append(clean(p.unit)).append('\t').append(clean(p.price)).append('\t')
                .append(clean(p.vat)).append('\t').append(clean(p.symbol)).append('\t').append(clean(p.alias)).append('\n')
        }
        return sb.toString()
    }

    /** Uszkodzone linie są pomijane (zamiast wywracać całą listę). */
    fun deserialize(text: String): List<Product> {
        val out = ArrayList<Product>()
        for (line in text.split('\n')) {
            if (line.isEmpty()) continue
            val f = line.split('\t')
            if (f.size != FIELDS) continue
            val p = parseProduct(f, 0) ?: continue
            out.add(p)
        }
        return out
    }

    /** Nazwa pliku z kopią listy dla danego komputera (adres i port), bez znaków specjalnych. */
    fun cacheFileName(host: String, port: Int): String =
        "produkty_" + host.trim().replace(Regex("[^0-9A-Za-z.\\-]"), "_") + "_" + port + ".tsv"

    fun save(file: File, list: List<Product>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(serialize(list), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) tmp.delete()
        }
    }

    fun load(file: File): List<Product> =
        if (file.isFile) runCatching { deserialize(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList()) else emptyList()
}
