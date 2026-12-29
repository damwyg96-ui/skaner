package pl.magazyn.foto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class CsvImportTest {
    private val header = "Lp.;Nazwa produktu;Kod produktu;Ilość;j.m;Kategoria VAT;Cena;Cena całościowa;Symbol dostawcy;Szukaj także jako;Kody dodatkowe"

    private fun csv(vararg rows: String): String = (listOf(header) + rows).joinToString("\r\n") + "\r\n"

    @Test
    fun czytaPodstawowyPlikZeSrednikami() {
        val text = csv(
            "1;KAMIS CURRY 20G;5900084266345;12;szt.;23%;1,99;23,88;K123;przyprawa;5900084235136",
            "2;MLEKO 3,2% 1L;;5,5;szt.;5%;3,10;17,05;;;"
        )
        val r = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!
        assertEquals(2, r.products.size)
        val p = r.products[0]
        assertEquals(2, p.row)
        assertEquals("KAMIS CURRY 20G", p.name)
        assertEquals("5900084266345", p.code)
        assertEquals("12", p.stock)
        assertEquals("szt.", p.unit)
        assertEquals("1.99", p.price)
        assertEquals("23%", p.vat)
        assertEquals("K123", p.symbol)
        assertEquals("przyprawa", p.alias)
        assertEquals(listOf("5900084235136"), p.codes)
        assertEquals(3, r.products[1].row)
        assertEquals("5.5", r.products[1].stock)
        assertEquals("", r.products[1].code)
        assertEquals(';', r.delimiter)
    }

    @Test
    fun numeryWierszyZgadzajaSieZExcelemPrzyPustychLiniach() {
        val text = header + "\r\n" + "1;A PRODUKT;;1;szt.;23%;1;1;;;\r\n" + ";;;;;;;;;;\r\n" + "3;B PRODUKT;;2;szt.;23%;1;2;;;\r\n"
        val r = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!
        assertEquals(listOf(2, 4), r.products.map { it.row })
    }

    @Test
    fun polaWCudzyslowieZSeparatoremCudzyslowemINowaLinia() {
        val text = header + "\r\n" + "1;\"KAWA \"\"INKA\"\"; 200G\";5901154049707;3;szt.;5%;9,99;29,97;;\"alfa\nbeta\";\r\n"
        val r = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!
        assertEquals("KAWA \"INKA\"; 200G", r.products[0].name)
        assertEquals("alfa beta", r.products[0].alias)
    }

    @Test
    fun bomUtf8IPrzecinkiJakoSeparator() {
        val text = "Lp.,Nazwa produktu,Kod produktu,Ilość,j.m\r\n1,CHLEB,,4,szt.\r\n"
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray(Charsets.UTF_8)
        val r = CsvImport.parse(bytes).result!!
        assertEquals(',', r.delimiter)
        assertEquals("CHLEB", r.products[0].name)
        assertEquals("4", r.products[0].stock)
        assertEquals("UTF-8", r.charset)
    }

    @Test
    fun windows1250ZPolskimiZnakami() {
        val text = csv("1;PARÓWKI Z SZYNKI ŻÓŁTE;;3;szt.;5%;1;1;;;")
        val bytes = text.toByteArray(Charset.forName("windows-1250"))
        val r = CsvImport.parse(bytes).result!!
        assertEquals("Windows-1250", r.charset)
        assertEquals("PARÓWKI Z SZYNKI ŻÓŁTE", r.products[0].name)
    }

    @Test
    fun nazwaBezTabulatorowIPionowychKresek() {
        val text = csv("1;A\tB|C  D;;1;szt.;5%;1;1;;;")
        val r = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!
        assertEquals("A B C  D", r.products[0].name)   // tak samo jak Clean-Text w odbiorniku (podwójna spacja zostaje)
    }

    @Test
    fun brakNaglowkaDajeKomunikat() {
        val p = CsvImport.parse("a;b;c\r\n1;2;3\r\n".toByteArray(Charsets.UTF_8))
        assertNull(p.result)
        assertTrue(p.error.contains("Nazwa produktu"))
        assertNull(CsvImport.parse(ByteArray(0)).result)
    }

    @Test
    fun naglowekMozeBycPozniejIKolumnyWInnejKolejnosci() {
        val text = "Raport;;\r\n\r\nNazwa produktu;Ilość;Kod produktu\r\nMASŁO 200G;7;5900000000000\r\n"
        val r = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!
        assertEquals(4, r.products[0].row)
        assertEquals("MASŁO 200G", r.products[0].name)
        assertEquals("7", r.products[0].stock)
        assertEquals("5900000000000", r.products[0].code)
    }

    @Test
    fun kodyDodatkoweZSrednikiemWPolu() {
        val text = csv("1;X;;1;szt.;5%;1;1;;;\"5900000000000;5900000000017\"")
        val r = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!
        assertEquals(listOf("5900000000000", "5900000000017"), r.products[0].codes)
    }

    @Test
    fun zaimportowanaListaDzialaWSzukaniuIDopasowaniu() {
        val text = csv("1;KAMIS CURRY 20G;5900084266345;12;szt.;23%;1,99;23,88;;;", "2;KAMIS PRZYPR.DO GULASZU 25G;;4;szt.;23%;2,10;8,40;;;")
        val list = CsvImport.parse(text.toByteArray(Charsets.UTF_8)).result!!.products
        assertEquals("KAMIS CURRY 20G", ProductIndex(list).findByCode("5900084266345")!!.name)
        val m = PhotoMatcher(list).suggest(OcrText.evidence(listOf(OcrLine("Kamis", 40f), OcrLine("Przyprawa do gulaszu", 40f), OcrLine("25 g", 20f))))
        assertEquals("KAMIS PRZYPR.DO GULASZU 25G", m.first().product.name)
    }
}
