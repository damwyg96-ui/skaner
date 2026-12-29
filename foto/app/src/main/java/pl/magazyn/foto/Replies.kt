package pl.magazyn.foto

/**
 * Odczytywanie odpowiedzi odbiornika na polecenia używane przez tę aplikację (SELECT, GETPROD, EDITPROD, PING)
 * i składanie poleceń. Czysty Kotlin, sprawdzany testami jednostkowymi. Zasady są te same co w Skanerze 4.
 */
object Replies {
    /** Odpowiedź na SELECT (wybór produktu z listy: odbiornik ustawia kursor w Excelu i czeka na ilość). */
    sealed class SelectResult {
        /** mode: ADD (arkusz Skanowanie), REMOVE (Usuwanie), NEWPROD (Nowy produkt) albo OTHER. */
        class Found(
            val mode: String, val name: String, val stock: String, val unit: String,
            val price: String, val vat: String, val row: Int
        ) : SelectResult()

        /** Excel zajęty albo czeka na poprzednią ilość: nic nie zostało wykonane. */
        class Busy(val text: String) : SelectResult()

        /** Wiersz w Excelu to już inny produkt (nazwa się nie zgadza): lista na telefonie jest nieaktualna. */
        class Stale(val text: String) : SelectResult()

        class Failed(val text: String) : SelectResult()
    }

    fun select(r: Reply): SelectResult {
        val f = r.f
        if (!r.ok) return SelectResult.Failed(r.error)
        if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "FOUND") {
            val row = f.getOrNull(8)?.toIntOrNull() ?: 0
            return SelectResult.Found(
                mode = f.getOrNull(2) ?: "OTHER", name = f.getOrNull(3).orEmpty(), stock = f.getOrNull(4).orEmpty(),
                unit = f.getOrNull(5).orEmpty(), price = f.getOrNull(6).orEmpty(), vat = f.getOrNull(7).orEmpty(), row = row
            )
        }
        if (f.getOrNull(0) == "BUSY") return SelectResult.Busy(ProtocolText.busyText(f.getOrNull(1)))
        if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "STALE") {
            return SelectResult.Stale(f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Produkt w bazie zmienił się w międzyczasie. Odśwież listę.")
        }
        return SelectResult.Failed(ProtocolText.friendlyErr(f.getOrNull(1)))
    }

    /** Dane produktu prosto z Excela (GETPROD): do edycji i do sprawdzenia stanu po niepewnym zapisie. */
    class ProductData(
        val row: Int, val code: String, val name: String, val stock: String,
        val unit: String, val price: String, val vat: String
    )

    sealed class ProductResult {
        class Ok(val data: ProductData) : ProductResult()
        class Busy(val text: String) : ProductResult()
        class Failed(val text: String) : ProductResult()
    }

    /** f: OK, PRODUCT, wiersz, kod, nazwa, stan, j.m., cena, VAT */
    fun getProd(r: Reply): ProductResult {
        val f = r.f
        if (!r.ok) return ProductResult.Failed(r.error)
        if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "PRODUCT") {
            val row = f.getOrNull(2)?.toIntOrNull() ?: return ProductResult.Failed("Odpowiedź komputera z danymi produktu jest uszkodzona.")
            return ProductResult.Ok(
                ProductData(
                    row = row, code = f.getOrNull(3).orEmpty(), name = f.getOrNull(4).orEmpty(), stock = f.getOrNull(5).orEmpty(),
                    unit = f.getOrNull(6).orEmpty(), price = f.getOrNull(7).orEmpty(), vat = f.getOrNull(8).orEmpty()
                )
            )
        }
        if (f.getOrNull(0) == "BUSY") return ProductResult.Busy(ProtocolText.busyText(f.getOrNull(1)))
        return ProductResult.Failed(ProtocolText.friendlyErr(f.getOrNull(1)))
    }

    sealed class EditResult {
        class Edited(val text: String, val unchanged: Boolean) : EditResult()
        class Busy(val text: String) : EditResult()
        class Failed(val text: String) : EditResult()
    }

    fun edit(r: Reply): EditResult {
        val f = r.f
        if (!r.ok) return EditResult.Failed(r.error)
        if (f.getOrNull(0) == "OK" && f.getOrNull(1) == "EDITED") {
            val text = f.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "Zapisano zmiany."
            return EditResult.Edited(text, text.startsWith("Bez zmian"))
        }
        if (f.getOrNull(0) == "BUSY") return EditResult.Busy(ProtocolText.busyText(f.getOrNull(1)))
        return EditResult.Failed(ProtocolText.friendlyErr(f.getOrNull(1)))
    }

    // ------------------------------------------------------------------ edycja produktu

    val VAT_RATES: List<Int> = listOf(0, 5, 8, 23)

    /** "23%" / "23" / "8,0" -> 23 / 23 / 8; null (czyli -1 w formularzu), gdy stawka jest nietypowa. */
    fun vatOf(raw: String): Int? {
        val v = raw.replace("%", "").replace(',', '.').trim().toDoubleOrNull() ?: return null
        return if (v == Math.floor(v) && v.toInt() in VAT_RATES) v.toInt() else null
    }

    class EditForm(val name: String, val code: String, val qty: String, val unit: String, val price: String, val vat: Int)

    /** Tekst błędu dla człowieka albo null, gdy formularz jest poprawny (te same zasady co w Skanerze 4). */
    fun validateEdit(name: String, unit: String, qty: String, price: String, vat: Int): String? {
        if (name.trim().isEmpty()) return "Wpisz nazwę produktu."
        if (unit.trim().isEmpty()) return "Wpisz jednostkę miary (np. szt.)."
        val q = qty.trim().replace(',', '.').toDoubleOrNull()
        if (q == null || q < 0.0) return "Ilość musi być liczbą (może być 0)."
        if (price.trim().isEmpty()) return "Wpisz cenę netto (może być 0)."
        val p = price.trim().replace(',', '.').toDoubleOrNull()
        if (p == null || p < 0.0) return "Cena musi być liczbą (np. 4,50)."
        if (vat < 0) return "Wybierz stawkę VAT."
        return null
    }

    private val CTRL = Regex("[\\t\\r\\n]+")

    /** Treść polecenia EDITPROD: wiersz, STARA nazwa (odbiornik sprawdza, czy to ten sam produkt), kod, nowa nazwa, ilość, j.m., VAT, cena. */
    fun editPayload(row: Int, origName: String, code: String, name: String, qty: String, unit: String, vat: Int, price: String): String =
        listOf(
            row.toString(), origName, code.replace(CTRL, " ").trim(), name.replace(CTRL, " ").trim(),
            qty.trim().replace(',', '.'), unit.trim(), vat.toString(), price.trim().replace(',', '.')
        ).joinToString("\t")

    /** Treść polecenia SELECT: wiersz i nazwa z listy telefonu (odbiornik odrzuci, gdy w Excelu jest inna). */
    fun selectPayload(row: Int, name: String): String = "$row\t${name.replace(CTRL, " ").trim()}"
}
