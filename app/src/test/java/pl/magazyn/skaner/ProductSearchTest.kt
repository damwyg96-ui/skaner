package pl.magazyn.skaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Testy szukania na prawdziwych nazwach produktów z Bazy (plik nazwy_kamix.txt: same nazwy, bez cen, kodów i symboli).
 * Kody, symbole i słowa "Szukaj także jako" są w testach sztuczne.
 */
class ProductSearchTest {

    private fun realNames(): List<String> {
        val stream = ProductSearchTest::class.java.getResourceAsStream("/nazwy_kamix.txt")
        assertNotNull("brak pliku nazwy_kamix.txt w zasobach testów", stream)
        return stream!!.bufferedReader(Charsets.UTF_8).readLines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Co drugi produkt dostaje sztuczny 13-cyfrowy kod, każdy - sztuczny 6-cyfrowy symbol. */
    private fun realProducts(): List<Product> = realNames().mapIndexed { i, name ->
        Product(
            row = 34 + i,
            code = if (i % 2 == 0) "590" + (1000000000L + i * 7919L).toString().padStart(10, '0') else "",
            name = name,
            stock = "0",
            unit = "szt.",
            price = "1",
            vat = "5%",
            symbol = (100000 + i * 7).toString()
        )
    }

    private fun top(idx: ProductIndex, q: String, n: Int, noCode: Boolean = false): List<String> =
        idx.search(q, noCode).take(n).map { it.product.name }

    // ------------------------------------------------------------------ prawdziwe nazwy

    @Test
    fun nazwy_sa_wczytane() {
        val names = realNames()
        assertTrue("za mało nazw: ${names.size}", names.size >= 1500)
        assertEquals("nazwy w pliku nie powinny się powtarzać więcej niż kilka razy", true, names.toSet().size >= names.size - 5)
    }

    @Test
    fun kazdy_produkt_jest_znajdowany_na_wiele_sposobow() {
        val prods = realProducts()
        val idx = ProductIndex(prods)
        val rnd = Random(1)
        val failures = ArrayList<String>()
        fun fail(msg: String) { if (failures.size < 40) failures.add(msg) }

        for (p in prods) {
            val words = p.name.split(Regex("\\s+")).filter { it.isNotBlank() }
            val folded = TextFold.fold(p.name)

            // cała nazwa: pierwszy wynik to ten produkt (albo produkt o nazwie identycznej po zdjęciu polskich znaków)
            var h = idx.search(p.name)
            if (h.isEmpty() || TextFold.fold(h[0].product.name) != folded) fail("cała nazwa '${p.name}' -> ${h.firstOrNull()?.product?.name}")

            // wielkie litery, bez polskich znaków
            h = idx.search(folded.uppercase())
            if (h.none { it.product.row == p.row }) fail("bez ogonków '${p.name}'")

            // pierwsze dwa słowa
            if (words.size >= 2) {
                h = idx.search(words.take(2).joinToString(" "))
                if (h.none { it.product.row == p.row }) fail("dwa pierwsze słowa '${p.name}'")
            }

            // każde słowo (min. 3 litery) osobno
            for (w in words) {
                val ww = w.trim('.', ',', '(', ')')
                if (ww.length >= 3) {
                    h = idx.search(ww)
                    if (h.none { it.product.row == p.row }) fail("słowo '$ww' z '${p.name}'")
                }
            }

            // dwa dowolne słowa, w dowolnej kolejności
            if (words.size >= 3) {
                val a = words[rnd.nextInt(words.size)]
                val b = words[rnd.nextInt(words.size)]
                h = idx.search("$b $a")
                if (h.none { it.product.row == p.row }) fail("dwa losowe '$b $a' z '${p.name}'")
            }

            // same początki słów (3 litery każdego słowa)
            val pre = words.map { it.trim('.', ',', '(', ')') }.filter { it.length >= 3 }.joinToString(" ") { it.take(3) }
            if (pre.isNotEmpty()) {
                h = idx.search(pre)
                if (h.none { it.product.row == p.row }) fail("początki słów '$pre' z '${p.name}'")
            }

            // końcówka kodu (4 i 6 cyfr) - wśród pierwszych 5; cały kod - na pierwszym miejscu
            if (p.hasCode) {
                for (n in intArrayOf(4, 6)) {
                    h = idx.search(p.code.takeLast(n))
                    val pos = h.indexOfFirst { it.product.row == p.row }
                    if (pos < 0 || pos >= 5) fail("końcówka kodu $n z '${p.name}' pozycja $pos")
                }
                h = idx.search(p.code)
                if (h.isEmpty() || h[0].product.row != p.row) fail("cały kod '${p.name}'")
            }

            // symbol dostawcy - na pierwszym miejscu
            h = idx.search(p.symbol)
            if (h.isEmpty() || h[0].product.row != p.row) fail("symbol '${p.symbol}' ${p.name}")
        }
        assertTrue("błędy szukania:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun trafnosc_znanych_zapytan() {
        val idx = ProductIndex(realProducts())

        // skróty hurtowni: "koncentrat pomidorowy" znajduje "KONC.POMID."
        val konc = top(idx, "koncentrat pomidorowy", 2)
        assertEquals(2, konc.size)
        assertTrue(konc.all { it.contains("KONC") && it.contains("POMID") })

        // pełne słowo przed skrótem, ale skróty też są na liście
        val herb = idx.search("herbata")
        assertTrue("za mało wyników dla 'herbata': ${herb.size}", herb.size >= 30)
        assertTrue(herb.take(10).all { it.product.name.contains("HERB") })
        assertTrue("pierwszy wynik powinien mieć całe słowo HERBATA", herb[0].product.name.contains("HERBATA"))

        // liczba mnoga / odmiana
        val par = top(idx, "parowki", 4)
        assertTrue(par.all { it.contains("PARÓWKI") })
        assertTrue(top(idx, "parowka", 6).all { it.contains("PARÓW") })
        assertTrue(top(idx, "banan", 1)[0].startsWith("BANANY"))

        // liczba z nazwy: "2%" ma być przed "3,2%"
        val mleko = top(idx, "mleko 2%", 1)
        assertTrue(mleko[0].contains(" 2% "))

        // kolejność słów w zapytaniu nie ma znaczenia
        assertEquals(top(idx, "galaretka w", 4).toSet(), top(idx, "w galaretka", 4).toSet())
        assertTrue(top(idx, "w galaretka", 4).all { it.startsWith("W GALARETKA") })

        // całe słowo "sok" przed słowami, które tylko zaczynają się od "sok" (SOKOŁÓW)
        val sok = idx.search("sok")
        assertTrue(sok.size >= 20)
        for (h in sok.take(20)) {
            val words = TextFold.words(TextFold.fold(h.product.name))
            assertTrue("'${h.product.name}' nie ma całego słowa SOK, a jest wśród pierwszych 20", "sok" in words)
        }

        // "chleb" - najpierw chleby
        assertTrue(top(idx, "chleb", 6).all { it.contains("CHLEB") })

        // zapytanie bez żadnego trafienia (żadne słowo nie pasuje do wszystkich naraz)
        assertTrue(idx.search("kawa inst zzzz").isEmpty())
        assertTrue(idx.search("qqqqqqq").isEmpty())
    }

    @Test
    fun szukanie_jest_szybkie() {
        val idx = ProductIndex(realProducts())
        val queries = listOf("ser", "sok", "kielbasa biala", "pasta do zebow", "mleko 2%", "5901", "w galaretka", "herb", "chleb", "koncentrat pomidorowy")
        // rozgrzewka
        for (q in queries) idx.search(q)
        val t0 = System.nanoTime()
        var n = 0
        repeat(20) { for (q in queries) { idx.search(q); n++ } }
        val msPer = (System.nanoTime() - t0) / 1e6 / n
        // na telefonie ok. 10 razy wolniej niż na komputerze CI - nadal ułamek sekundy
        assertTrue("jedno zapytanie trwa średnio $msPer ms", msPer < 25.0)
    }

    @Test
    fun budowa_indeksu_jest_szybka() {
        val prods = realProducts()
        val t0 = System.nanoTime()
        val idx = ProductIndex(prods)
        val ms = (System.nanoTime() - t0) / 1e6
        assertEquals(prods.size, idx.size)
        assertTrue("budowa indeksu trwa $ms ms", ms < 2000.0)
    }

    // ------------------------------------------------------------------ małe sztuczne bazy

    private fun p(row: Int, name: String, code: String = "", symbol: String = "", alias: String = "") =
        Product(row, code, name, "0", "szt.", "1", "23%", symbol, alias)

    @Test
    fun szukanie_po_koncowce_kodu_i_symbolu() {
        val idx = ProductIndex(
            listOf(
                p(2, "SER GOUDA", code = "5900000000017", symbol = "123456"),
                p(3, "SER EDAM", code = "5900000009999", symbol = "654321"),
                p(4, "SER SALAMI", symbol = "111222"),
                p(5, "MASŁO 82% 200G", code = "5901234567890")
            )
        )
        assertEquals("SER GOUDA", top(idx, "0017", 1)[0])
        assertEquals("SER EDAM", top(idx, "9999", 1)[0])
        assertEquals("SER GOUDA", top(idx, "5900000000017", 1)[0])
        assertEquals("SER GOUDA", top(idx, "123456", 1)[0])
        assertEquals("SER SALAMI", top(idx, "111222", 1)[0])
        assertEquals("SER SALAMI", top(idx, "1222", 1)[0])       // końcówka symbolu
        assertEquals("MASŁO 82% 200G", top(idx, "7890", 1)[0])
        assertTrue(idx.search("000000").map { it.product.name }.containsAll(listOf("SER GOUDA", "SER EDAM")))
    }

    @Test
    fun filtr_tylko_bez_kodu() {
        val idx = ProductIndex(
            listOf(
                p(2, "PARÓWKI SOKOŁÓW", code = "5900000000017"),
                p(3, "PARÓWKI ŁUKÓW"),
                p(4, "KIEŁBASA BIAŁA"),
                p(5, "SER GOUDA", code = "5900000000024")
            )
        )
        assertEquals(listOf("PARÓWKI ŁUKÓW"), idx.search("parowki", true).map { it.product.name })
        assertEquals(2, idx.search("parowki", false).size)
        // pusty tekst + filtr = lista wszystkich produktów bez kodu
        val all = idx.search("", true).map { it.product.name }
        assertEquals(setOf("PARÓWKI ŁUKÓW", "KIEŁBASA BIAŁA"), all.toSet())
        // pusty tekst bez filtra = nic (nie wypisujemy całej bazy)
        assertTrue(idx.search("", false).isEmpty())
    }

    @Test
    fun wlasne_slowa_szukaj_takze_jako() {
        val idx = ProductIndex(
            listOf(
                p(2, "BAT DURACELL LR6 4SZT", alias = "baterie paluszki"),
                p(3, "PA ELMEX 75ML", alias = "pasta do zębów"),
                p(4, "PARÓWKI SOKOŁÓW")
            )
        )
        assertEquals("BAT DURACELL LR6 4SZT", top(idx, "baterie", 1)[0])
        assertEquals("BAT DURACELL LR6 4SZT", top(idx, "paluszki duracell", 1)[0])
        assertEquals("PA ELMEX 75ML", top(idx, "pasta do zebow", 1)[0])
        assertEquals("PA ELMEX 75ML", top(idx, "pasta elmex", 1)[0])
        assertTrue(idx.search("pasta parowki").isEmpty())
    }

    @Test
    fun polskie_znaki_wielkosc_liter_i_spacje() {
        val idx = ProductIndex(listOf(p(2, "ŻUBRÓWKA ŁOWICZ 0,5L"), p(3, "ŁÓDZKI MIÓD")))
        assertEquals("ŻUBRÓWKA ŁOWICZ 0,5L", top(idx, "zubrowka", 1)[0])
        assertEquals("ŻUBRÓWKA ŁOWICZ 0,5L", top(idx, "  ŻUBRÓWKA   lowicz ", 1)[0])
        assertEquals("ŁÓDZKI MIÓD", top(idx, "LODZKI miod", 1)[0])
        assertTrue(idx.search("").isEmpty())
        assertTrue(idx.search("   ").isEmpty())
    }

    @Test
    fun wszystkie_wpisane_slowa_musza_pasowac() {
        val idx = ProductIndex(listOf(p(2, "SER GOUDA PLASTRY"), p(3, "SER EDAM BLOK"), p(4, "SZYNKA PLASTRY")))
        assertEquals(setOf("SER GOUDA PLASTRY"), idx.search("ser plastry").map { it.product.name }.toSet())
        assertEquals(setOf("SER GOUDA PLASTRY", "SZYNKA PLASTRY"), idx.search("plastry").map { it.product.name }.toSet())
        assertTrue(idx.search("ser szynka").isEmpty())
    }

    // ------------------------------------------------------------------ pobieranie listy

    private fun plist(from: Int, next: Int, vararg prods: List<String>): List<String> =
        listOf("OK", "PLIST", from.toString(), next.toString(), prods.size.toString()) + prods.flatMap { it }

    private val prodA = listOf("34", "5900000000017", "SOKOŁÓW PARÓWKI", "25", "szt.", "4.5", "5%", "123456", "")
    private val prodB = listOf("35", "", "BANANY", "1.5", "kg", "5.99", "5%", "654321", "owoce")

    @Test
    fun odpowiedz_z_lista_jest_poprawnie_czytana() {
        val c = ProductSync.parseChunk(plist(34, 0, prodA, prodB))
        assertNotNull(c)
        assertEquals(34, c!!.from)
        assertEquals(0, c.next)
        assertEquals(2, c.products.size)
        assertEquals("SOKOŁÓW PARÓWKI", c.products[0].name)
        assertEquals("5900000000017", c.products[0].code)
        assertTrue(c.products[0].hasCode)
        assertFalse(c.products[1].hasCode)
        assertEquals("654321", c.products[1].symbol)
        assertEquals("owoce", c.products[1].alias)
        assertEquals(35, c.products[1].row)
    }

    @Test
    fun uszkodzona_odpowiedz_jest_odrzucana() {
        assertNull(ProductSync.parseChunk(listOf("ERR", "coś")))
        assertNull(ProductSync.parseChunk(listOf("BUSY", "EXCEL")))
        assertNull(ProductSync.parseChunk(listOf("OK", "LIST", "0")))
        // zapowiedziano 2 produkty, jest 1 (urwana odpowiedź)
        assertNull(ProductSync.parseChunk(listOf("OK", "PLIST", "34", "0", "2") + prodA))
        // za dużo pól
        assertNull(ProductSync.parseChunk(plist(34, 0, prodA) + "x"))
        // numer wiersza nie jest liczbą / jest za mały
        assertNull(ProductSync.parseChunk(plist(34, 0, listOf("x") + prodA.drop(1))))
        assertNull(ProductSync.parseChunk(plist(34, 0, listOf("1") + prodA.drop(1))))
        // brak nagłówka
        assertNull(ProductSync.parseChunk(emptyList()))
        // pusta lista jest poprawna (0 produktów)
        val empty = ProductSync.parseChunk(listOf("OK", "PLIST", "2", "0", "0"))
        assertNotNull(empty)
        assertTrue(empty!!.products.isEmpty())
    }

    private val prodA8 = prodA + "5900000000101;5900000000102"
    private val prodB8 = prodB + ""

    @Test
    fun odpowiedz_protokolu_8_ma_kody_dodatkowe() {
        val c = ProductSync.parseChunk(plist(34, 0, prodA8, prodB8), withCodes = true)
        assertNotNull(c)
        assertEquals(listOf("5900000000101", "5900000000102"), c!!.products[0].codes)
        assertTrue(c.products[1].codes.isEmpty())
        assertEquals("5900000000017", c.products[0].code)
        assertEquals("owoce", c.products[1].alias)
    }

    @Test
    fun odpowiedz_protokolu_8_porzadkuje_kody_dodatkowe() {
        val a = prodA + " 111 ; ;222;111; "
        val c = ProductSync.parseChunk(plist(34, 0, a), withCodes = true)!!
        assertEquals(listOf("111", "222"), c.products[0].codes)
    }

    @Test
    fun liczba_pol_musi_pasowac_do_wersji_protokolu() {
        // odpowiedź starego odbiornika (9 pól) czytana jako protokół 8 i odwrotnie jest odrzucana, a nie źle poskładana
        assertNull(ProductSync.parseChunk(plist(34, 0, prodA, prodB), withCodes = true))
        assertNull(ProductSync.parseChunk(plist(34, 0, prodA8, prodB8), withCodes = false))
        assertNotNull(ProductSync.parseChunk(plist(34, 0, prodA, prodB), withCodes = false))
    }

    @Test
    fun kopia_na_telefonie_zachowuje_kody_dodatkowe_i_czyta_stare_kopie() {
        val list = listOf(
            Product(34, "5900000000017", "SOKOŁÓW PARÓWKI", "25", "szt.", "4.5", "5%", "123456", "parówki", listOf("5900000000101", "5900000000102")),
            Product(35, "", "BANANY", "0", "kg", "", "zw.", "", "", listOf("2000000000015"))
        )
        val back = ProductSync.deserialize(ProductSync.serialize(list))
        assertEquals(list, back)
        // kopia z wersji 4.0 (9 pól, bez kodów dodatkowych) nadal się wczytuje
        val old = "34\t5900000000017\tSOKOŁÓW PARÓWKI\t25\tszt.\t4.5\t5%\t123456\tparówki\n"
        val loaded = ProductSync.deserialize(old)
        assertEquals(1, loaded.size)
        assertTrue(loaded[0].codes.isEmpty())
        assertEquals("5900000000017", loaded[0].code)
    }

    @Test
    fun porcje_sa_skladane_bez_powtorzen() {
        val a = ProductSync.parseChunk(plist(34, 36, prodA, prodB))!!
        val b = ProductSync.parseChunk(plist(36, 0, prodB, listOf("40", "", "MASŁO", "3", "szt.", "6", "5%", "", "")))!!
        val all = ProductSync.merge(listOf(a, b))
        assertEquals(listOf(34, 35, 40), all.map { it.row })
    }

    @Test
    fun kopia_na_telefonie_zachowuje_dane() {
        val list = listOf(
            Product(34, "5900000000017", "SOKOŁÓW PARÓWKI \"EKSTRA\" 100%", "25", "szt.", "4.5", "5%", "123456", "parówki"),
            Product(35, "", "ZE\tTABULATOREM\nI ENTEREM", "0", "kg", "", "zw.", "", "")
        )
        val back = ProductSync.deserialize(ProductSync.serialize(list))
        assertEquals(2, back.size)
        assertEquals(list[0], back[0])
        assertEquals("ZE TABULATOREM I ENTEREM", back[1].name)   // znaki sterujące zamienione na spacje
        assertEquals("zw.", back[1].vat)
        // uszkodzona linia jest pomijana, reszta zostaje
        val damaged = "34\tx\n" + ProductSync.serialize(list)
        assertEquals(2, ProductSync.deserialize(damaged).size)
    }

    @Test
    fun kopia_jest_zapisywana_i_odczytywana_z_pliku() {
        val dir = java.nio.file.Files.createTempDirectory("skaner-test").toFile()
        try {
            val file = java.io.File(dir, ProductSync.cacheFileName("192.168.0.15", 5599))
            assertTrue(ProductSync.load(file).isEmpty())
            val list = realProducts().take(300)
            ProductSync.save(file, list)
            assertEquals(list, ProductSync.load(file))
            // nadpisanie
            ProductSync.save(file, list.take(10))
            assertEquals(10, ProductSync.load(file).size)
            assertFalse(java.io.File(dir, file.name + ".tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nazwa_pliku_kopii_nie_ma_znakow_specjalnych() {
        assertEquals("produkty_192.168.0.15_5599.tsv", ProductSync.cacheFileName("192.168.0.15", 5599))
        assertEquals("produkty_biuro_pc_5599.tsv", ProductSync.cacheFileName(" biuro/pc ", 5599))
        assertTrue(ProductSync.cacheFileName("a\\b:c", 1).matches(Regex("[0-9A-Za-z._\\-]+")))
    }

    @Test
    fun nowy_stan_z_potwierdzenia_komputera() {
        assertEquals("27", StockText.after("Dodano 2 szt. do: SOKOŁÓW PARÓWKI (było 25, jest 27)"))
        assertEquals("7.5", StockText.after("Dodano 2,5 kg do: SER GOUDA (było 5, jest 7,5)"))
        assertEquals("0", StockText.after("Usunięto 3 szt. z: MLEKO (było 3, jest 0)"))
        assertEquals("-2", StockText.after("Usunięto 5 szt. z: MLEKO (było 3, jest -2)"))
        // nazwa produktu może zawierać "jest" - liczy się ostatnie wystąpienie
        assertEquals("4", StockText.after("Dodano 1 szt. do: TO JEST 9) (było 3, jest 4)"))
        assertNull(StockText.after("Zapisano w Excelu."))
        assertNull(StockText.after("Ilość wpisana do Excela, ale nie udało się odczytać potwierdzenia. Sprawdź stan produktu na komputerze."))
        assertNull(StockText.after(""))
    }

    @Test
    fun zmiana_stanu_jednego_produktu_w_indeksie() {
        val list = realProducts().take(200)
        val index = ProductIndex(list)
        val target = list[7]
        assertTrue(index.updateStock(target.row, "123.5"))
        val hit = index.search(target.name).firstOrNull { it.product.row == target.row }
        assertNotNull("zmieniony produkt nadal da się znaleźć", hit)
        assertEquals("123.5", hit!!.product.stock)
        // inne produkty bez zmian
        val other = list[8]
        assertEquals(other.stock, index.search(other.name).first { it.product.row == other.row }.product.stock)
        assertFalse(index.updateStock(99999, "1"))
        assertEquals(list.size, index.size)
    }
}
