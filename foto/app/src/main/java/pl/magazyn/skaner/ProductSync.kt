package pl.magazyn.skaner

import java.io.File

/**
 * Pobieranie listy produktów z komputera porcjami (polecenie LISTALL) i zapis kopii na telefonie.
 * Czysty Kotlin (bez Androida), żeby dało się to sprawdzić zwykłymi testami jednostkowymi.
 *
 * Odpowiedź komputera (jedna linia, pola rozdzielone tabulatorem):
 *   OK, PLIST, od_wiersza, następny_wiersz (0 = to była ostatnia porcja), ile_produktów,
 *   potem dla każdego produktu 9 pól: wiersz, kod, nazwa, stan, j.m., cena, VAT, symbol dostawcy, "szukaj także jako";
 *   od protokołu 8 (odbiornik 3.4, na żądanie "od_wiersza<TAB>8") jest też 10. pole: kody dodatkowe z kolumny K ("kod;kod").
 */
object ProductSync {
    const val FIELDS = 9
    const val FIELDS_V8 = 10
    private const val HEADER = 5

    class Chunk(val from: Int, val next: Int, val products: List<Product>)

    /** Kody dodatkowe z jednego pola ("kod;kod"): bez pustych i powtórzonych. */
    fun parseCodes(field: String): List<String> =
        field.split(';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /**
     * Zwraca null, gdy odpowiedź jest uszkodzona (liczba pól nie zgadza się z zapowiedzianą liczbą produktów).
     * [withCodes] = true, gdy odpowiedź jest w protokole 8 (10 pól na produkt, w tym kody dodatkowe).
     */
    fun parseChunk(f: List<String>, withCodes: Boolean = false): Chunk? {
        if (f.getOrNull(0) != "OK" || f.getOrNull(1) != "PLIST") return null
        val from = f.getOrNull(2)?.toIntOrNull() ?: return null
        val next = f.getOrNull(3)?.toIntOrNull() ?: return null
        val count = f.getOrNull(4)?.toIntOrNull() ?: return null
        val width = if (withCodes) FIELDS_V8 else FIELDS
        if (count < 0 || f.size != HEADER + count * width) return null
        val list = ArrayList<Product>(count)
        for (i in 0 until count) {
            val p = parseProduct(f, HEADER + i * width, withCodes) ?: return null
            list.add(p)
        }
        return Chunk(from, next, list)
    }

    private fun parseProduct(f: List<String>, at: Int, withCodes: Boolean): Product? {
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
            alias = f[at + 8],
            codes = if (withCodes) parseCodes(f[at + 9]) else emptyList()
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
                .append(clean(p.vat)).append('\t').append(clean(p.symbol)).append('\t').append(clean(p.alias)).append('\t')
                .append(clean(p.codes.joinToString(";"))).append('\n')
        }
        return sb.toString()
    }

    /** Uszkodzone linie są pomijane (zamiast wywracać całą listę). Kopia sprzed wersji 4.1 ma 9 pól (bez kodów dodatkowych). */
    fun deserialize(text: String): List<Product> {
        val out = ArrayList<Product>()
        for (line in text.split('\n')) {
            if (line.isEmpty()) continue
            val f = line.split('\t')
            if (f.size != FIELDS && f.size != FIELDS_V8) continue
            val p = parseProduct(f, 0, f.size == FIELDS_V8) ?: continue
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
