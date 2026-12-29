# ============================================================
#  ODBIORNIK SKANERA DO EXCELA  (wersja 3.4.0)
#  - wpisuje kody z telefonu (z Enterem) w aktywne okno Excela,
#  - odsyla do telefonu nazwe i stan produktu z arkusza "Baza",
#  - przyjmuje ilosc wpisana na telefonie i wstawia ja w pole Ilosc,
#  - przelacza tryb Dodawanie/Usuwanie, szuka produktow po nazwie,
#    dodaje nowe produkty do Bazy, edytuje istniejace i cofa ostatnia operacje (z telefonu),
#  - odpowiada na zapytanie telefonu "gdzie jest komputer?" (wykrywanie w sieci),
#  - przekazuje telefonowi cala liste produktow (szukanie na telefonie), przypisuje kod do istniejacego produktu,
#    zeruje stany przed remanentem (z kopia zapasowa pliku),
#  - obsluguje kilka kodow kreskowych na produkt (kolumna K Bazy "Kody dodatkowe", skoroszyt v22),
#  - zapisuje plik Excela na polecenie telefonu ("Zapisz teraz"), podaje telefonowi stan zapisu
#    i prowadzi dziennik operacji (odbiornik-dziennik.txt).
# ============================================================

# ---------- USTAWIENIA (mozesz zmienic) ----------
$Port            = 5599     # ten sam port wpisz w aplikacji
$Haslo           = "1234"   # PIN - ten sam wpisz w aplikacji (same cyfry)
$DodajEnter      = $true    # po kodzie naciskaj Enter (potrzebne dla makr w Excelu)
$MaxWierszBazy   = 3000     # ile wierszy arkusza Baza przeszukiwac
$PortWykrywania  = 5598     # UDP: telefon szuka tu komputera w sieci
$MaxWyniki       = 15       # ile wynikow szukania pokazac na telefonie
$BusyWaitMs      = 3000     # ile ms czekac, az Excel przestanie byc zajety (np. zapisuje plik), zanim telefon dostanie "Excel zajety"
$PoZapisieMs     = 10000    # po wpisaniu ilosci: tyle ms czekac na odczyt potwierdzenia (telefon nie moze dostac BUSY po udanym zapisie)
$ZapisujCzasy    = $true    # zapis czasow polecen do pliku odbiornik-czasy.txt (obok odbiornika)
$ZapisujDziennik = $true    # dziennik operacji z telefonu (ilosci, nowe produkty, edycje...) w pliku odbiornik-dziennik.txt - zabezpieczenie na wypadek awarii Excela
# --------------------------------------------------

$WersjaProtokolu = 8
$LiczbaWPorcji   = 500     # ile wierszy Bazy telefon pobiera w jednej porcji (lista produktow)

try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
try { $Host.UI.RawUI.WindowTitle = "Odbiornik skanera do Excela" } catch { }
Add-Type -AssemblyName System.Windows.Forms

Add-Type @"
using System;
using System.Globalization;
using System.Runtime.InteropServices;
public class SkanerWin32 {
    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
    public static uint PidOf(IntPtr h) { uint p; GetWindowThreadProcessId(h, out p); return p; }

    // Tekst komorki jako kod: liczby (np. 5901234123457) bez czesci dziesietnej, tekst bez spacji na brzegach.
    private static string CellText(object k) {
        if (k == null) return "";
        if (k is double) return ((double)k).ToString("0", CultureInfo.InvariantCulture);
        return Convert.ToString(k, CultureInfo.InvariantCulture).Trim();
    }
    // Numer wiersza (liczony od 1 = pierwszy wiersz zakresu) z kodem rowny ktoremus z kandydatow; 0 = brak. Wiersz 1 (naglowek) pomijany.
    public static int FindCode(object[,] v, string[] cands) {
        int lb = v.GetLowerBound(0), ub = v.GetUpperBound(0), lc = v.GetLowerBound(1);
        for (int r = lb + 1; r <= ub; r++) {
            string s = CellText(v[r, lc]);
            if (s.Length == 0) continue;
            for (int i = 0; i < cands.Length; i++) {
                if (string.Equals(s, cands[i], StringComparison.Ordinal)) return r - lb + 1;
            }
        }
        return 0;
    }
    // Kolumna K "Kody dodatkowe" (kody oddzielone srednikiem): numer wiersza (liczony od 1 = pierwszy wiersz zakresu) z ktoryms z kandydatow; 0 = brak.
    public static int FindAlias(object[,] v, string[] cands) {
        int lb = v.GetLowerBound(0), ub = v.GetUpperBound(0), lc = v.GetLowerBound(1);
        for (int r = lb + 1; r <= ub; r++) {
            string s = CellText(v[r, lc]);
            if (s.Length == 0) continue;
            string[] t = s.Split(';');
            for (int j = 0; j < t.Length; j++) {
                string x = t[j].Trim();
                if (x.Length == 0) continue;
                for (int i = 0; i < cands.Length; i++) {
                    if (string.Equals(x, cands[i], StringComparison.Ordinal)) return r - lb + 1;
                }
            }
        }
        return 0;
    }
    // Wiersz Bazy A:J przekazany przez makro (od indeksu start: puste = brak, "n123.5" = liczba, "sTekst" = tekst) jako tablica 2D
    // indeksowana od 1 - taka sama jak Range.Value2 z Excela.
    public static object[,] ParseRow(string[] f, int start) {
        Array a = Array.CreateInstance(typeof(object), new int[] { 1, 10 }, new int[] { 1, 1 });
        for (int i = 0; i < 10; i++) {
            string t = (start + i < f.Length) ? f[start + i] : "";
            object val = null;
            if (t.Length > 0) {
                if (t[0] == 'n') { double d; if (double.TryParse(t.Substring(1), NumberStyles.Float, CultureInfo.InvariantCulture, out d)) val = d; }
                else if (t[0] == 's') val = t.Substring(1);
            }
            a.SetValue(val, 1, i + 1);
        }
        return (object[,])a;
    }
    // Ostatni wiersz (liczony od 1 = pierwszy wiersz zakresu) z niepusta wartoscia; naglowek (wiersz 1) pomijany; 1 = brak danych.
    public static int LastNonEmpty(object[,] v) {
        int lb = v.GetLowerBound(0), ub = v.GetUpperBound(0), lc = v.GetLowerBound(1);
        for (int r = ub; r > lb; r--) {
            if (CellText(v[r, lc]).Length > 0) return r - lb + 1;
        }
        return 1;
    }
}
public class SkanerConsole {
    [DllImport("kernel32.dll")]
    private static extern IntPtr GetStdHandle(int nStdHandle);
    [DllImport("kernel32.dll")]
    private static extern bool GetConsoleMode(IntPtr h, out uint mode);
    [DllImport("kernel32.dll")]
    private static extern bool SetConsoleMode(IntPtr h, uint mode);
    // Klikniecie w okno konsoli (zaznaczanie tekstu) wstrzymuje program. Wylaczamy ten tryb.
    public static bool WylaczQuickEdit() {
        IntPtr h = GetStdHandle(-10);
        uint m;
        if (!GetConsoleMode(h, out m)) return false;
        m = (m & ~0x0040u) | 0x0080u;
        return SetConsoleMode(h, m);
    }
}
"@

$Inv = [System.Globalization.CultureInfo]::InvariantCulture

# ---------- pomocnicze ----------

# Pomiar czasu polecenia (konsola i plik odbiornik-czasy.txt): ms spedzone w wywolaniach Excela i na czekaniu na zajety Excel.
$script:TmCom  = 0
$script:TmBusy = 0
# Do kiedy wolno czekac na zajety Excel w biezacym poleceniu (ustawia Handle-Line).
$script:BusyUntil = [DateTime]::MinValue
# Ile operacji z telefonu wykonano od ostatniego zapisu pliku (do informacji "niezapisane operacje" w aplikacji).
$script:OpsBezZapisu = 0
# Szybka sciezka (skoroszyt v20): jedno wywolanie makra zamiast kilkudziesieciu wywolan Excela z zewnatrz.
$script:FastWb = ""                          # nazwa skoroszytu z makrami v20 (pamiec podreczna; czyszczona przy bledzie)
$script:FastOffUntil = [DateTime]::MinValue  # do kiedy nie probowac szybkiej sciezki (np. stary plik bez makr v20)
$script:UsedFast = $false                    # czy biezace polecenie obsluzono szybkim makrem
$script:FastMeasured = $false
$Sep1 = [char[]]@([char]1)

# Excel bywa chwilowo zajety (np. zapisuje plik w tle) - wtedy odrzuca wywolania. Zwraca $true, gdy po krotkiej
# pauzie warto sprobowac jeszcze raz; $false, gdy czas oczekiwania dla tego polecenia minal.
function Wait-Busy {
    if ([DateTime]::UtcNow -ge $script:BusyUntil) { return $false }
    Start-Sleep -Milliseconds 100
    $script:TmBusy += 100
    return $true
}

function Test-ComBusy($ex) {
    # Excel odrzuca wywolania, gdy edytujesz komorke albo jest otwarte okno dialogowe.
    while ($null -ne $ex) {
        $h = $ex.HResult
        if ($h -eq -2147418111 -or $h -eq -2146777998 -or $h -eq -2147417846) { return $true }
        $ex = $ex.InnerException
    }
    return $false
}

# Makro nie istnieje albo makra sa wylaczone (Excel zglasza wtedy ogolny blad 1004).
function Test-MacroMissing($ex) {
    while ($null -ne $ex) {
        if ($ex.HResult -eq -2146827284) { return $true }
        $ex = $ex.InnerException
    }
    return $false
}

# WAZNE (Windows PowerShell 5.1): wyjatek z ODCZYTU wlasciwosci obiektu COM jest po cichu pomijany -
# PowerShell zwraca $null zamiast bledu. Przez to zajety Excel (okno dialogowe, edycja komorki)
# wygladal jak "brak Excela", a kod trafial prosto w okno dialogowe. Dlatego wlasciwosci Excela
# czytamy i zapisujemy przez InvokeMember - on zawsze zglasza blad (z kodem HRESULT w wyjatku).
function Get-P($o, [string]$name, $a = $null) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        try {
            $r = $o.GetType().InvokeMember($name, [System.Reflection.BindingFlags]"GetProperty,InvokeMethod", $null, $o, $a)
            break
        } catch {
            if ((Test-ComBusy $_.Exception) -and (Wait-Busy)) { continue }
            $script:TmCom += $sw.ElapsedMilliseconds
            throw
        }
    }
    $script:TmCom += $sw.ElapsedMilliseconds
    return ,$r
}

function Set-P($o, [string]$name, $v) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        try {
            [void]$o.GetType().InvokeMember($name, [System.Reflection.BindingFlags]::SetProperty, $null, $o, @($v))
            break
        } catch {
            if ((Test-ComBusy $_.Exception) -and (Wait-Busy)) { continue }
            $script:TmCom += $sw.ElapsedMilliseconds
            throw
        }
    }
    $script:TmCom += $sw.ElapsedMilliseconds
}

# Czy dwa okna naleza do tego samego programu? W nowszym Excelu kazdy skoroszyt moze miec wlasne okno,
# a Application.Hwnd to tylko jedno z nich - dlatego porownujemy proces, a nie sam uchwyt okna.
function Test-SameApp([int64]$a, [int64]$b) {
    if ($a -eq $b) { return $true }
    $pa = [SkanerWin32]::PidOf([IntPtr]$a)
    $pb = [SkanerWin32]::PidOf([IntPtr]$b)
    return ($pa -ne 0 -and $pa -eq $pb)
}

function Get-Excel {
    $xl = $null
    try { $xl = [System.Runtime.InteropServices.Marshal]::GetActiveObject("Excel.Application") } catch { $xl = $null }
    return $xl
}

function Format-Num($x) {
    if ($null -eq $x) { return "" }
    if ($x -is [double]) { return $x.ToString("0.###", $Inv) }
    return ([string]$x).Trim()
}

function Clean-Text($s) {
    if ($null -eq $s) { return "" }
    return (([string]$s) -replace "[\t\r\n|]", " ").Trim()
}

# Male litery bez polskich znakow - do szukania po nazwie ("parowki" znajdzie "PARÓWKI").
function Remove-Diacritics([string]$s) {
    $s = $s.ToLowerInvariant().Replace([string][char]0x142, "l")
    $d = $s.Normalize([System.Text.NormalizationForm]::FormD)
    $sb = New-Object System.Text.StringBuilder
    foreach ($ch in $d.ToCharArray()) {
        if ([System.Globalization.CharUnicodeInfo]::GetUnicodeCategory($ch) -ne [System.Globalization.UnicodeCategory]::NonSpacingMark) { [void]$sb.Append($ch) }
    }
    return $sb.ToString()
}

$script:NormCache = @{}
function Get-NormName([string]$s) {
    if ($script:NormCache.ContainsKey($s)) { return $script:NormCache[$s] }
    if ($script:NormCache.Count -gt 20000) { $script:NormCache = @{} }
    $n = Remove-Diacritics $s
    $script:NormCache[$s] = $n
    return $n
}

# Dane jednego wiersza Bazy (v = tablica Range.Value2, indeksowana od 1).
function Get-RowInfo($v, [int]$r, [int]$nr = 0, [bool]$zKodami = $false) {
    if ($nr -le 0) { $nr = $r }
    $dod = ""
    if ($zKodami -and $v.GetUpperBound(1) -ge 11) { $dod = (@(Get-AliasList $v[$r, 11]) -join ";") }
    $ks = $v[$r, 3]
    if ($ks -is [double]) { $ks = $ks.ToString("0", $Inv) }
    $stan = Format-Num $v[$r, 4]
    if ($stan -eq "") { $stan = "0" }
    $vat = $v[$r, 6]
    if ($vat -is [double]) { $vs = ([math]::Round($vat * 100, 2)).ToString("0.##", $Inv) + "%" } else { $vs = Clean-Text $vat }
    return @{
        Row   = $nr
        Code  = ([string]$ks).Trim()
        Name  = (Clean-Text $v[$r, 2])
        Stock = $stan
        Unit  = (Clean-Text $v[$r, 5])
        Price = (Format-Num $v[$r, 7])
        Vat   = $vs
        Sym   = (Clean-Text $v[$r, 9])
        Alias = (Clean-Text $v[$r, 10])
        Codes = $dod
    }
}

# Kody dodatkowe z komorki kolumny K ("kod;kod"): tablica niepustych kodow bez spacji na brzegach.
# Zwraca kody pojedynczo (bez "," - wywolujacy owija w @(...), zeby zawsze dostac tablice).
function Get-AliasList($k) {
    $t = Get-CellCode $k
    if ($t -eq "") { return }
    foreach ($x in $t.Split(";")) { $y = $x.Trim(); if ($y -ne "") { $y } }
}

# Czy skoroszyt ma kolumne K "Kody dodatkowe" (skoroszyt v22 lub nowszy) - czyta tylko naglowek.
function Test-KolumnaK($wb) {
    $h = Read-Zakres $wb "K1:K1"
    return (([string]$h).Trim() -ceq "Kody dodatkowe")
}

# Wiersz produktu, ktory ma ktorys z kodow $kand w kolumnie C albo (gdy $zK) w kolumnie K; wiersz $pomin jest pomijany. 0 = zaden.
# Porownanie bez rozrozniania wielkosci liter - tak jak w Excelu.
function Find-CodeOwnerRow($v, [string[]]$kand, [int]$pomin, [bool]$zK) {
    for ($r = 2; $r -le $MaxWierszBazy; $r++) {
        if ($r -eq $pomin) { continue }
        $ks = Get-CellCode $v[$r, 3]
        if ($ks -ne "" -and ($kand -contains $ks)) { return $r }
        if ($zK) {
            foreach ($t in @(Get-AliasList $v[$r, 11])) { if ($kand -contains $t) { return $r } }
        }
    }
    return 0
}

# Skoroszyt z arkuszem "Baza" (aktywny albo pierwszy z otwartych). $null = nie ma.
# Gdy Excel jest zajety - zglasza wyjatek (rozpoznawalny przez Test-ComBusy).
function Find-Book($xl) {
    $wb = $null
    try { $wb = Get-P $xl "ActiveWorkbook"; $null = Get-P (Get-P $wb "Worksheets") "Item" @("Baza") } catch { if (Test-ComBusy $_.Exception) { throw }; $wb = $null }
    if ($null -eq $wb) {
        $wbs = Get-P $xl "Workbooks"
        $ile = [int](Get-P $wbs "Count")
        for ($i = 1; $i -le $ile; $i++) {
            try { $w = Get-P $wbs "Item" @($i); $null = Get-P (Get-P $w "Worksheets") "Item" @("Baza"); $wb = $w; break } catch { if (Test-ComBusy $_.Exception) { throw } }
        }
    }
    return ,$wb
}

# Wycinek arkusza Baza (np. "C1:C3000" albo "A15:J15"); zwraca tablice 2D indeksowana od 1.
# Czytamy tylko to, co potrzebne - odczyt 30 000 komorek (A1:J3000) przy kazdym skanie byl zbedny.
function Read-Zakres($wb, [string]$adres) {
    $baza = Get-P (Get-P $wb "Worksheets") "Item" @("Baza")
    $zakres = Get-P $baza "Range" @($adres)
    $v = Get-P $zakres "Value2"
    return ,$v
}

function Read-Baza($wb) {
    $baza = Get-P (Get-P $wb "Worksheets") "Item" @("Baza")
    $zakres = Get-P $baza "Range" @(("A1:K" + $MaxWierszBazy))
    $v = Get-P $zakres "Value2"
    return ,$v
}

# Opis sytuacji w Excelu dla kodu $kod.
# Status: NOCOM (nie widze Excela/bazy), COM (polaczono, bez szukania), FOUND, NOTFOUND,
#         WAITING (kursor czeka w polu Ilosc), BUSY (Excel zajety), FOCUS (aktywne inne okno)
# Sheet:  ADD / REMOVE (aktywny arkusz Skanowanie / Usuwanie), OTHER (inny arkusz), "" (nieznany)
function Get-Context([string]$kod) {
    $c = @{ Status = "NOCOM"; Mode = "OTHER"; Sheet = ""; Row = 0; Code = ""; Name = ""; Stock = ""; Unit = ""; Price = ""; Vat = "" }
    $xl = Get-Excel
    if ($null -eq $xl) { return $c }
    try {
        $wb = Find-Book $xl
        if ($null -eq $wb) { return $c }
        $c.Status = "COM"

        # czy Excel jest aktywnym oknem (zeby nie wpisac kodu np. do przegladarki)
        $fg = [SkanerWin32]::GetForegroundWindow().ToInt64()
        $excelFocused = Test-SameApp $fg ([int64](Get-P $xl "Hwnd"))

        $aktywny = $false
        try { $aktywny = ([string](Get-P (Get-P $xl "ActiveWorkbook") "Name") -eq [string](Get-P $wb "Name")) } catch { if (Test-ComBusy $_.Exception) { throw } }
        if ($aktywny) {
            $arkusz = [string](Get-P (Get-P $xl "ActiveSheet") "Name")
            if ($arkusz -eq "Skanowanie") { $c.Sheet = "ADD" } elseif ($arkusz -eq "Usuwanie") { $c.Sheet = "REMOVE" } elseif ($arkusz -eq "Nowy produkt") { $c.Sheet = "NEWPROD"; $c.Mode = "NEWPROD" } else { $c.Sheet = "OTHER" }
            if ($c.Sheet -eq "ADD" -or $c.Sheet -eq "REMOVE") {
                $komorka = Get-P $xl "ActiveCell"
                $row = [int](Get-P $komorka "Row")
                $col = [int](Get-P $komorka "Column")
                if ($row -eq 3 -and $col -eq 3) {
                    $c.Status = "WAITING"
                    return $c
                }
                if ($row -eq 3 -and $col -eq 2) { $c.Mode = $c.Sheet }
            }
        }

        if ([string]::IsNullOrEmpty($kod)) { return $c }

        if ((-not $excelFocused) -and $c.Mode -ne "NEWPROD") {   # w trybie NEWPROD nic nie wpisujemy klawiatura
            $c.Status = "FOCUS"
            return $c
        }

        # szukanie kodu w arkuszu Baza (kolumna C); dopasowuje tez 12/13-cyfrowe warianty EAN/UPC
        $kandydaci = @($kod)
        if ($kod -match '^[0-9]{12}$') { $kandydaci += ("0" + $kod) }
        if ($kod -match '^0[0-9]{12}$') { $kandydaci += $kod.Substring(1) }

        $kolC = Read-Zakres $wb ("C1:C" + $MaxWierszBazy)
        $znaleziony = [SkanerWin32]::FindCode($kolC, [string[]]$kandydaci)

        # nie ma w kolumnie C: skoroszyt v22 ma jeszcze kolumne K "Kody dodatkowe"
        if ($znaleziony -eq 0 -and (Test-KolumnaK $wb)) {
            $kolK = Read-Zakres $wb ("K1:K" + $MaxWierszBazy)
            $znaleziony = [SkanerWin32]::FindAlias($kolK, [string[]]$kandydaci)
        }

        if ($znaleziony -eq 0) {
            $c.Status = "NOTFOUND"
            return $c
        }

        $v1 = Read-Zakres $wb ("A" + $znaleziony + ":J" + $znaleziony)
        $i = Get-RowInfo $v1 1 $znaleziony
        $c.Row   = $znaleziony
        $c.Code  = $i.Code
        $c.Name  = $i.Name
        $c.Stock = $i.Stock
        $c.Unit  = $i.Unit
        $c.Price = $i.Price
        $c.Vat   = $i.Vat
        $c.Status = "FOUND"
        return $c
    } catch {
        if (Test-ComBusy $_.Exception) { $c.Status = "BUSY" } else { $c.Status = "NOCOM" }
        return $c
    }
}

# Wstawia ilosc w pole C3 aktywnego arkusza Skanowanie/Usuwanie (uruchamia makro Excela).
function Set-Quantity([double]$q) {
    $f = Invoke-Fast "TelefonIlosc" @($q) $true
    if ($f.Ok) {
        $p = $f.Text.Split($Sep1)
        if ($p[0] -eq "OK") {
            $it = ""
            if ($p.Count -ge 3) { $it = $p[2] }
            $tx = ""
            if ($p.Count -ge 2) { $tx = $p[1] }
            return @{ Ok = $true; Busy = $false; Text = $tx; Item = $it }
        }
        if ($p[0] -eq "ERR") { return @{ Ok = $false; Busy = $false; Text = ($(if ($p.Count -ge 2) { $p[1] } else { "Excel nie przyjął ilości." })) } }
        if ($p[0] -ne "OTHERWB") {
            # nieznana odpowiedz makra: nie wiadomo, czy ilosc zostala wpisana - nie powtarzamy operacji starą sciezka
            return @{ Ok = $false; Busy = $false; Text = "Nie udało się potwierdzić zapisu ilości (nieoczekiwana odpowiedź Excela). Sprawdź stan produktu na komputerze, zanim powtórzysz operację." }
        }
        $script:FastWb = ""     # aktywny inny skoroszyt (makro nic nie zrobilo) - stara sciezka sama go znajdzie
    } elseif ($f.Reason -eq "BUSY") {
        return @{ Ok = $false; Busy = $true; Text = "" }
    } elseif ($f.Reason -eq "FAIL") {
        return @{ Ok = $false; Busy = $false; Text = "Nie udało się potwierdzić zapisu ilości (Excel nie odpowiedział). Sprawdź stan produktu na komputerze, zanim powtórzysz operację." }
    }
    $xl = Get-Excel
    if ($null -eq $xl) { return @{ Ok = $false; Busy = $false; Text = "Odbiornik nie widzi otwartego Excela." } }
    $ws = $null
    try {
        $ws = Get-P $xl "ActiveSheet"
        $nazwa = [string](Get-P $ws "Name")
        if ($nazwa -ne "Skanowanie" -and $nazwa -ne "Usuwanie") {
            return @{ Ok = $false; Busy = $false; Text = "W Excelu aktywny jest arkusz '$nazwa'. Przejdź do Skanowania lub Usuwania." }
        }
        $b3 = [string](Get-P (Get-P $ws "Range" @("B3")) "Value2")
        if ($b3.Trim() -eq "") {
            return @{ Ok = $false; Busy = $false; Text = "Najpierw zeskanuj kod produktu." }
        }
        Set-P (Get-P $ws "Range" @("C3")) "Value2" $q
    } catch {
        if (Test-ComBusy $_.Exception) { return @{ Ok = $false; Busy = $true; Text = "" } }
        return @{ Ok = $false; Busy = $false; Text = ("Błąd Excela: " + $_.Exception.Message) }
    }
    # Ilosc jest juz w Excelu. Od tej chwili NIE wolno zwrocic "zajety" - telefon powtorzylby operacje i ilosc zostalaby dopisana drugi raz.
    # Excel moze byc chwilowo zajety (dzwiek, zapis pliku) - czekamy na niego dluzej.
    $script:BusyUntil = [DateTime]::UtcNow.AddMilliseconds($PoZapisieMs)
    try {
        $po = [string](Get-P (Get-P $ws "Range" @("B3")) "Value2")
        if ($po.Trim() -ne "") {
            return @{ Ok = $false; Busy = $false; Text = "Excel nie przyjął ilości. Sprawdź komunikat na komputerze." }
        }
        $txt = Clean-Text (Get-P (Get-P $ws "Range" @("B18")) "Value2")
        return @{ Ok = $true; Busy = $false; Text = $txt; Item = $b3 }
    } catch {
        return @{ Ok = $true; Busy = $false; Text = "Ilość wpisana do Excela, ale nie udało się odczytać potwierdzenia (Excel zajęty). Sprawdź stan produktu na komputerze."; Item = $b3 }
    }
}

# Czysci oczekujacy kod (B3, C3) w arkuszu Skanowanie/Usuwanie.
function Clear-Scan {
    $xl = Get-Excel
    if ($null -eq $xl) { return }
    try {
        $ws = Get-P $xl "ActiveSheet"
        $nazwa = [string](Get-P $ws "Name")
        if ($nazwa -eq "Skanowanie" -or $nazwa -eq "Usuwanie") {
            $b3 = Get-P $ws "Range" @("B3")
            $c3 = Get-P $ws "Range" @("C3")
            $null = Get-P $b3 "ClearContents"
            $null = Get-P $c3 "ClearContents"
            $null = Get-P $b3 "Select"
        }
    } catch { }
}

function Stamp { return (Get-Date -Format "HH:mm:ss") }

# ---------- polecenia v3: tryb, szukanie, wybor, nowy produkt, cofanie ----------

$MsgModulTelefon = "Cofanie z telefonu wymaga dodatkowego modułu makr w Excelu (KOD 7 - patrz instrukcja)."
$MsgMakra = "Excel nie uruchomił makra. Sprawdź, czy plik magazynu jest otwarty z włączonymi makrami (żółty pasek Włącz zawartość)."

function Result-Err([string]$t) { return @{ Ok = $false; Busy = $false; Text = $t } }
function Result-Busy { return @{ Ok = $false; Busy = $true; Text = "" } }
# Lista na telefonie jest nieaktualna (produkt zmieniony/usuniety na komputerze) - telefon pobierze ja ponownie.
function Result-Stale([string]$t) { return @{ Ok = $false; Busy = $false; Stale = $true; Text = $t } }

# Wykonuje $body z polaczeniem do Excela i skoroszytu z "Baza"; bledy COM zamienia na wynik (Ok/Busy/Text).
function Invoke-Xl([scriptblock]$body, $arg = $null) {
    $xl = Get-Excel
    if ($null -eq $xl) { return (Result-Err "Odbiornik nie widzi otwartego Excela.") }
    try {
        $wb = Find-Book $xl
        if ($null -eq $wb) { return (Result-Err "Odbiornik nie widzi skoroszytu z arkuszem Baza. Otwórz plik magazynu w Excelu.") }
        return (& $body $xl $wb $arg)
    } catch {
        if (Test-ComBusy $_.Exception) { return (Result-Busy) }
        return (Result-Err ("Błąd Excela: " + $_.Exception.Message))
    }
}

# Uruchamia makro z tego skoroszytu (Application.Run). Zwraca to, co zwroci makro.
function Run-Macro($xl, $wb, [string]$name) {
    $full = "'" + [string](Get-P $wb "Name") + "'!" + $name
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        try {
            $r = $xl.GetType().InvokeMember("Run", [System.Reflection.BindingFlags]::InvokeMethod, $null, $xl, @($full))
            break
        } catch {
            if ((Test-ComBusy $_.Exception) -and (Wait-Busy)) { continue }
            $script:TmCom += $sw.ElapsedMilliseconds
            throw
        }
    }
    $script:TmCom += $sw.ElapsedMilliseconds
    return ,$r
}

# Uruchamia makro z argumentami (Application.Run); ponawia, gdy Excel jest zajety (odrzucone wywolanie nie zostalo wykonane).
function Invoke-RunArgs($xl, [string]$full, [object[]]$margs) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $a = @($full)
    if ($null -ne $margs) { $a += $margs }
    while ($true) {
        try {
            $r = $xl.GetType().InvokeMember("Run", [System.Reflection.BindingFlags]::InvokeMethod, $null, $xl, $a)
            break
        } catch {
            if ((Test-ComBusy $_.Exception) -and (Wait-Busy)) { continue }
            $script:TmCom += $sw.ElapsedMilliseconds
            throw
        }
    }
    $script:TmCom += $sw.ElapsedMilliseconds
    return ,$r
}

# Jednorazowy pomiar: ile trwa jedno wywolanie Excela z zewnatrz (wiersz w oknie i w odbiornik-czasy.txt).
function Measure-ExcelCall($xl) {
    if ($script:FastMeasured) { return }
    $script:FastMeasured = $true
    try {
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        for ($i = 0; $i -lt 5; $i++) { $null = Get-P $xl "Hwnd" }
        $ms = [math]::Round($sw.ElapsedMilliseconds / 5.0)
        $t = "pomiar: jedno wywolanie Excela z zewnatrz trwa srednio " + $ms + " ms"
        Write-Host ((Stamp) + "  " + $t) -ForegroundColor DarkGray
        if ($ZapisujCzasy -and $null -ne $PlikCzasow) {
            try { Add-Content -LiteralPath $PlikCzasow -Value ((Get-Date -Format "yyyy-MM-dd HH:mm:ss") + "  " + $t) -Encoding UTF8 } catch { }
        }
    } catch { }
}

# Uruchamia szybkie makro skoroszytu v20 jednym wywolaniem. Wynik: @{ Ok; Text } (Text = pola rozdzielone znakiem o kodzie 1)
# albo @{ Ok = $false; Reason = NOFAST (brak makr - uzyj starej sciezki) | BUSY (Excel zajety) | NOCOM (brak Excela/skoroszytu) | FAIL (tylko $mut) }.
# $mut = makro zmienia dane (wpisanie ilosci): nieznany blad NIE jest ponawiany ani zastepowany stara sciezka, zeby nie dopisac ilosci drugi raz.
function Invoke-Fast([string]$macro, [object[]]$margs = @(), [bool]$mut = $false) {
    if ([DateTime]::UtcNow -lt $script:FastOffUntil) { return @{ Ok = $false; Reason = "NOFAST" } }
    $xl = Get-Excel
    if ($null -eq $xl) { return @{ Ok = $false; Reason = "NOCOM" } }
    for ($proba = 0; $proba -lt 2; $proba++) {
        try {
            if ($script:FastWb -eq "") {
                $wb = Find-Book $xl
                if ($null -eq $wb) { return @{ Ok = $false; Reason = "NOCOM" } }
                $script:FastWb = [string](Get-P $wb "Name")
                Measure-ExcelCall $xl
            }
            $r = Invoke-RunArgs $xl ("'" + $script:FastWb + "'!" + $macro) $margs
            $script:UsedFast = $true
            return @{ Ok = $true; Text = [string]$r }
        } catch {
            if (Test-ComBusy $_.Exception) { return @{ Ok = $false; Reason = "BUSY" } }
            $brak = (Test-MacroMissing $_.Exception)
            $msg = $_.Exception.Message
            $script:FastWb = ""
            if ($mut -and -not $brak) { return @{ Ok = $false; Reason = "FAIL"; Text = $msg } }
            if ($proba -ge 1 -or (-not $brak)) {
                $script:FastOffUntil = [DateTime]::UtcNow.AddSeconds(30)
                return @{ Ok = $false; Reason = "NOFAST" }
            }
        }
    }
    return @{ Ok = $false; Reason = "NOFAST" }
}

# To samo co Get-Context, ale jednym wywolaniem makra TelefonStan (razem z szukaniem kodu w Bazie i danymi znalezionego wiersza).
# $null = szybka sciezka niedostepna albo aktywny jest inny skoroszyt - wtedy wolajacy uzywa Get-Context.
function Get-ContextFast([string]$kod) {
    $cands = ""
    if (-not [string]::IsNullOrEmpty($kod)) {
        $kandydaci = @($kod)
        if ($kod -match '^[0-9]{12}$') { $kandydaci += ("0" + $kod) }
        if ($kod -match '^0[0-9]{12}$') { $kandydaci += $kod.Substring(1) }
        $cands = ($kandydaci -join "|")
    }
    $c = @{ Status = "COM"; Mode = "OTHER"; Sheet = ""; Row = 0; Code = ""; Name = ""; Stock = ""; Unit = ""; Price = ""; Vat = ""; Saved = ""; Last = ""; Ver = 0 }
    $f = Invoke-Fast "TelefonStan" @($cands)
    if (-not $f.Ok) {
        if ($f.Reason -eq "BUSY") { $c.Status = "BUSY"; return $c }
        if ($f.Reason -eq "NOCOM") { $c.Status = "NOCOM"; return $c }
        return $null
    }
    $p = $f.Text.Split($Sep1)
    if ($p.Count -lt 10 -or $p[0] -ne "OK") { return $null }
    if ($p[1] -ne "1") { return $null }

    $fg = [SkanerWin32]::GetForegroundWindow().ToInt64()
    $hw = [int64]0
    [void][int64]::TryParse($p[5], [ref]$hw)
    $excelFocused = Test-SameApp $fg $hw

    $c.Saved = "0"
    if ($p[6] -eq "1") { $c.Saved = "1" }
    $full = $p[7]
    if ($full -ne "" -and [System.IO.File]::Exists($full)) { try { $c.Last = [System.IO.File]::GetLastWriteTime($full).ToString("HH:mm:ss") } catch { } }
    $ver = 0
    [void][int]::TryParse($p[8], [ref]$ver)
    $c.Ver = $ver

    $arkusz = $p[2]
    if ($arkusz -eq "Skanowanie") { $c.Sheet = "ADD" } elseif ($arkusz -eq "Usuwanie") { $c.Sheet = "REMOVE" } elseif ($arkusz -eq "Nowy produkt") { $c.Sheet = "NEWPROD"; $c.Mode = "NEWPROD" } else { $c.Sheet = "OTHER" }
    if ($c.Sheet -eq "ADD" -or $c.Sheet -eq "REMOVE") {
        $row = 0; $col = 0
        [void][int]::TryParse($p[3], [ref]$row)
        [void][int]::TryParse($p[4], [ref]$col)
        if ($row -eq 3 -and $col -eq 3) { $c.Status = "WAITING"; return $c }
        if ($row -eq 3 -and $col -eq 2) { $c.Mode = $c.Sheet }
    }
    if ([string]::IsNullOrEmpty($kod)) { return $c }
    if ((-not $excelFocused) -and $c.Mode -ne "NEWPROD") { $c.Status = "FOCUS"; return $c }

    $zn = 0
    [void][int]::TryParse($p[9], [ref]$zn)
    if ($zn -eq 0) { $c.Status = "NOTFOUND"; return $c }
    $v1 = [SkanerWin32]::ParseRow([string[]]$p, 10)
    $i = Get-RowInfo $v1 1 $zn
    $c.Row   = $zn
    $c.Code  = $i.Code
    $c.Name  = $i.Name
    $c.Stock = $i.Stock
    $c.Unit  = $i.Unit
    $c.Price = $i.Price
    $c.Vat   = $i.Vat
    $c.Status = "FOUND"
    return $c
}

function Switch-Sheet($wb, [string]$nazwa) {
    $ws = Get-P (Get-P $wb "Worksheets") "Item" @($nazwa)
    $null = $wb.Activate()
    $null = $ws.Activate()
    $null = (Get-P $ws "Range" @("B3")).Select()
}

# Nazwa aktywnego arkusza skanowania w tym skoroszycie ("" gdy aktywny jest inny arkusz/skoroszyt).
function Get-ActiveScanSheet($xl, $wb) {
    try {
        if ([string](Get-P (Get-P $xl "ActiveWorkbook") "Name") -ne [string](Get-P $wb "Name")) { return "" }
        $n = [string](Get-P (Get-P $xl "ActiveSheet") "Name")
        if ($n -eq "Skanowanie" -or $n -eq "Usuwanie" -or $n -eq "Nowy produkt") { return $n }
    } catch { if (Test-ComBusy $_.Exception) { throw } }
    return ""
}

# Przelacza arkusz na Skanowanie (ADD) albo Usuwanie (REMOVE) i czysci oczekujace pozycje.
function Switch-Mode([string]$mode) {
    $f = Invoke-Fast "TelefonTryb" @($mode)
    if ($f.Ok) {
        $p = $f.Text.Split($Sep1)
        if ($p[0] -eq "OK") { return @{ Ok = $true; Busy = $false; Text = $mode } }
        if ($p[0] -eq "ERR") { return (Result-Err ($(if ($p.Count -ge 2) { $p[1] } else { "Nie udało się przełączyć trybu." }))) }
    } elseif ($f.Reason -eq "BUSY") {
        return (Result-Busy)
    }
    return (Invoke-Xl {
        param($xl, $wb, $mode)
        $cel = "Skanowanie"
        if ($mode -eq "REMOVE") { $cel = "Usuwanie" }
        if ($mode -eq "NEWPROD") { $cel = "Nowy produkt" }   # formularz "Nowy produkt" (B3 = kod) zostaje tak, jak go zostawiono
        foreach ($n in @("Skanowanie", "Usuwanie")) {
            $s = Get-P (Get-P $wb "Worksheets") "Item" @($n)
            $null = (Get-P $s "Range" @("B3")).ClearContents()
            $null = (Get-P $s "Range" @("C3")).ClearContents()
        }
        Switch-Sheet $wb $cel
        return @{ Ok = $true; Busy = $false; Text = $mode }
    } $mode)
}

# Szukanie produktow po fragmentach nazwy (wszystkie slowa, dowolna kolejnosc, bez polskich znakow).
function Find-Products([string]$text) {
    return (Invoke-Xl {
        param($xl, $wb, $text)
        $tokens = @((Remove-Diacritics $text) -split '\s+' | Where-Object { $_ -ne "" })
        if ($tokens.Count -eq 0) { return (Result-Err "Wpisz fragment nazwy produktu.") }
        $v = Read-Baza $wb
        $rows = New-Object System.Collections.ArrayList
        $total = 0
        for ($r = 2; $r -le $MaxWierszBazy; $r++) {
            $nm = $v[$r, 2]
            if ($null -eq $nm) { continue }
            $ns = [string]$nm
            if ($ns.Trim() -eq "") { continue }
            $norm = Get-NormName $ns
            $ok = $true
            foreach ($t in $tokens) {
                if ($norm.IndexOf($t, [System.StringComparison]::Ordinal) -lt 0) { $ok = $false; break }
            }
            if ($ok) {
                $total++
                if ($rows.Count -lt $MaxWyniki) { [void]$rows.Add($r) }
            }
        }
        $items = @()
        foreach ($r in $rows) { $items += ,(Get-RowInfo $v $r) }
        return @{ Ok = $true; Busy = $false; Text = ""; Total = $total; Items = $items }
    } $text)
}

# Wybiera produkt z wiersza Bazy tak, jak robi to makro po wyszukiwaniu: wpisuje w B3 "NAZWA (#wiersz)".
# Makro przechodzi wtedy do pola Ilosc, a dalej dziala zwykle polecenie QTY.
function Pick-Product([int]$row, $nazwa = $null) {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        $row = $a.Row; $nazwa = $a.Name
        if ($row -lt 2 -or $row -gt $MaxWierszBazy) { return (Result-Err "Nieprawidłowy numer produktu.") }
        $v = Read-Zakres $wb ("A" + $row + ":J" + $row)
        if ($null -eq $v[1, 2] -or ([string]$v[1, 2]).Trim() -eq "") { return (Result-Stale "Tego produktu nie ma już w Bazie. Odświeżam listę.") }
        $info = Get-RowInfo $v 1 $row
        if ($null -ne $nazwa -and $info.Name -cne $nazwa) { return (Result-Stale "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.") }
        $ws = Get-P $xl "ActiveSheet"
        $arkusz = [string](Get-P $ws "Name")
        if ($arkusz -ne "Skanowanie" -and $arkusz -ne "Usuwanie") {
            return (Result-Err "W Excelu aktywny jest arkusz '$arkusz'. Wybierz tryb Dodawanie lub Usuwanie.")
        }
        $txt = "(#" + $row + ")"
        if ($info.Name -match '^[\p{L}\p{Nd}]') { $txt = $info.Name + " " + $txt }   # nazwa zaczynajaca sie od znaku specjalnego mogla by byc wzorem
        Set-P (Get-P $ws "Range" @("B3")) "Value2" $txt
        $kom = Get-P $xl "ActiveCell"
        $r3 = [int](Get-P $kom "Row")
        $c3 = [int](Get-P $kom "Column")
        if (-not ($r3 -eq 3 -and $c3 -eq 3)) {
            $null = (Get-P $ws "Range" @("B3")).ClearContents()
            return (Result-Err "Excel nie przyjął produktu. Sprawdź komunikat na komputerze.")
        }
        $tryb = "ADD"
        if ($arkusz -eq "Usuwanie") { $tryb = "REMOVE" }
        return @{ Ok = $true; Busy = $false; Text = ""; Info = $info; Mode = $tryb }
    } @{ Row = $row; Name = $nazwa })
}

# Wybor produktu z listy telefonu jednym wywolaniem makra TelefonWybierz (sprawdza tez wiersz, nazwe, arkusz i kursor w C3).
# $null = szybka sciezka niedostepna (wolajacy uzywa Get-Context + Pick-Product). Wynik jak z Pick-Product, plus Waiting = kursor czeka w polu Ilosc.
function Select-ProductFast([int]$row, $nazwa) {
    $n = ""
    if ($null -ne $nazwa) { $n = [string]$nazwa }
    $f = Invoke-Fast "TelefonWybierz" @($row, $n)
    if (-not $f.Ok) {
        if ($f.Reason -eq "BUSY") { return (Result-Busy) }
        return $null
    }
    $p = $f.Text.Split($Sep1)
    $txt = ""
    if ($p.Count -ge 2) { $txt = $p[1] }
    switch ($p[0]) {
        "OK" {
            $v = [SkanerWin32]::ParseRow([string[]]$p, 2)
            $info = Get-RowInfo $v 1 $row
            return @{ Ok = $true; Busy = $false; Text = ""; Info = $info; Mode = $txt }
        }
        "STALE" { return (Result-Stale $txt) }
        "BUSY"  { return @{ Ok = $false; Busy = $false; Waiting = $true; Text = "" } }
        "ERR"   { return (Result-Err $txt) }
        default { $script:FastWb = ""; return $null }
    }
}

# Sprawdza dane nowego produktu tak samo jak makro w Excelu. Zwraca tekst bledu albo $null.
function Test-NewProduct([hashtable]$p) {
    if ($p.Code -ne "" -and $p.Code -notmatch '^[0-9A-Za-z .\-_/]{1,64}$') { return "Kod zawiera niedozwolone znaki." }
    if ($p.Name -eq "") { return "Wpisz nazwę produktu." }
    if ($p.Name.Length -gt 100) { return "Nazwa produktu jest za długa (maksymalnie 100 znaków)." }
    if ($p.Name -match '^[=+\-@]') { return "Nazwa nie może zaczynać się od znaku = + - lub @." }
    if ($p.Unit -notmatch '^[\p{L}.]{1,10}$') { return "Nieprawidłowa jednostka miary (np. szt., op., kg)." }
    if ($p.Qty -lt 0 -or $p.Qty -gt 1000000) { return "Ilość musi być liczbą nieujemną." }
    $ulam = (@("kg", "g", "l", "m", "mb") -contains $p.Unit)
    if ((-not $ulam) -and $p.Qty -ne [math]::Floor($p.Qty)) { return ("Dla j.m. '" + $p.Unit + "' wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m).") }
    if (@(0, 5, 8, 23) -notcontains $p.Vat) { return "VAT musi wynosić 0%, 5%, 8% lub 23%." }
    if ($p.Price -lt 0 -or $p.Price -gt 10000000) { return "Cena musi być liczbą nieujemną." }
    return $null
}

# Dodaje nowy produkt do Bazy: wypelnia arkusz "Nowy produkt" i uruchamia to samo makro co przycisk DODAJ.
function Add-Product([hashtable]$p) {
    return (Invoke-Xl {
        param($xl, $wb, $p)
        $v = Read-Baza $wb
        $ost = 1
        $dup = ""
        for ($r = 2; $r -le $MaxWierszBazy; $r++) {
            $nm = $v[$r, 2]
            if ($null -ne $nm -and ([string]$nm).Trim() -ne "") { $ost = $r }
            if ($dup -eq "" -and $p.Code -ne "") {
                $k = $v[$r, 3]
                if ($null -ne $k) {
                    if ($k -is [double]) { $ks = $k.ToString("0", $Inv) } else { $ks = ([string]$k).Trim() }
                    if ($ks -eq $p.Code) { $dup = Clean-Text $v[$r, 2]; if ($dup -eq "") { $dup = "(bez nazwy)" } }
                }
            }
        }
        if ($dup -eq "" -and $p.Code -ne "" -and ([string]$v[1, 11]).Trim() -ceq "Kody dodatkowe") {
            $wk = Find-CodeOwnerRow $v ([string[]]@($p.Code)) 0 $true
            if ($wk -gt 0) { $dup = Clean-Text $v[$wk, 2]; if ($dup -eq "") { $dup = "(bez nazwy)" } }
        }
        if ($dup -ne "") { return (Result-Err ("Produkt o tym kodzie już istnieje w bazie: " + $dup + ".")) }
        if (($ost + 1) -gt $MaxWierszBazy) { return (Result-Err "Baza jest pełna.") }

        $arkusz0 = Get-ActiveScanSheet $xl $wb
        $np = Get-P (Get-P $wb "Worksheets") "Item" @("Nowy produkt")
        $null = (Get-P $np "Range" @("B3:B8")).ClearContents()
        if ($p.Code -ne "") { Set-P (Get-P $np "Range" @("B3")) "Value2" $p.Code }
        Set-P (Get-P $np "Range" @("B4")) "Value2" $p.Name
        Set-P (Get-P $np "Range" @("B5")) "Value2" ([double]$p.Qty)
        Set-P (Get-P $np "Range" @("B6")) "Value2" $p.Unit
        Set-P (Get-P $np "Range" @("B7")) "Value2" ([double]($p.Vat / 100.0))
        Set-P (Get-P $np "Range" @("B8")) "Value2" ([double]$p.Price)

        $bladRun = $null
        $wyjatek = $null
        try {
            $null = Run-Macro $xl $wb "DodajNowyProdukt"
        } catch {
            if (Test-MacroMissing $_.Exception) { $bladRun = $MsgMakra } else { $wyjatek = $_.Exception }
        }
        if ($null -ne $bladRun -or $null -ne $wyjatek) {
            try { $null = (Get-P $np "Range" @("B3:B8")).ClearContents() } catch { }
            if ($null -ne $wyjatek) { throw $wyjatek }
            return (Result-Err $bladRun)
        }

        $b4 = [string](Get-P (Get-P $np "Range" @("B4")) "Value2")
        if ($b4.Trim() -ne "") {
            # makro nie dodalo produktu (np. pokazalo komunikat) - posprzataj formularz
            try {
                $null = (Get-P $np "Range" @("B3:B8")).ClearContents()
                if ($arkusz0 -ne "") { Switch-Sheet $wb $arkusz0 }
            } catch { }
            return (Result-Err "Excel nie dodał produktu. Sprawdź komunikat na komputerze.")
        }
        $txt = Clean-Text (Get-P (Get-P $np "Range" @("B12")) "Value2")
        if ($arkusz0 -ne "") { Switch-Sheet $wb $arkusz0 }   # makro przeniosło widok do Bazy - wracamy do skanowania
        return @{ Ok = $true; Busy = $false; Text = $txt }
    } $p)
}

# Dane jednego produktu (do formularza edycji na telefonie).
function Get-Product([int]$row) {
    return (Invoke-Xl {
        param($xl, $wb, $row)
        if ($row -lt 2 -or $row -gt $MaxWierszBazy) { return (Result-Err "Nieprawidłowy numer produktu.") }
        $v = Read-Baza $wb
        if ($null -eq $v[$row, 2] -or ([string]$v[$row, 2]).Trim() -eq "") { return (Result-Err "Tego produktu nie ma już w Bazie. Wyszukaj ponownie.") }
        return @{ Ok = $true; Busy = $false; Text = ""; Info = (Get-RowInfo $v $row) }
    } $row)
}

# Stawka VAT zapisana w komorce (liczba 0.05 albo tekst "5%") jako liczba procent; $null gdy nie da sie odczytac.
function Get-VatPercent($x) {
    if ($x -is [double]) { return [math]::Round($x * 100, 2) }
    $t = ([string]$x).Trim().Replace("%", "").Replace(",", ".")
    $d = 0.0
    if ([double]::TryParse($t, [System.Globalization.NumberStyles]::Float, $Inv, [ref]$d)) { return $d }
    return $null
}

function Get-Number($x) {
    if ($x -is [double]) { return $x }
    $d = 0.0
    if ($null -ne $x -and [double]::TryParse(([string]$x).Trim().Replace(",", "."), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$d)) { return $d }
    return 0.0
}

# Edycja produktu w Bazie: zapisuje tylko pola, ktore sie zmienily (zostaje format kodu, VAT itd.).
# Tak samo jak reczna zmiana w arkuszu Baza - bez wpisu w Historii.
function Edit-Product([int]$row, [string]$orig, [hashtable]$p) {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        $row = $a.Row; $orig = $a.Orig; $p = $a.P
        if ($row -lt 2 -or $row -gt $MaxWierszBazy) { return (Result-Err "Nieprawidłowy numer produktu.") }
        $v = Read-Baza $wb
        if ($null -eq $v[$row, 2] -or ([string]$v[$row, 2]).Trim() -eq "") { return (Result-Err "Tego produktu nie ma już w Bazie. Wyszukaj ponownie.") }
        $stara = Get-RowInfo $v $row
        if ($stara.Name -cne $orig) { return (Result-Err "Produkt w bazie zmienił się w międzyczasie. Wyszukaj go ponownie.") }

        if ($p.Code -ne "") {
            for ($r = 2; $r -le $MaxWierszBazy; $r++) {
                if ($r -eq $row) { continue }
                $k = $v[$r, 3]
                if ($null -eq $k) { continue }
                if ($k -is [double]) { $ks = $k.ToString("0", $Inv) } else { $ks = ([string]$k).Trim() }
                if ($ks -eq $p.Code) {   # bez rozrozniania wielkosci liter - tak jak sprawdza to Excel
                    $kto = Clean-Text $v[$r, 2]
                    if ($kto -eq "") { $kto = "(bez nazwy)" }
                    return (Result-Err ("Inny produkt ma już ten kod: " + $kto + "."))
                }
            }
            if (([string]$v[1, 11]).Trim() -ceq "Kody dodatkowe") {
                if (@(Get-AliasList $v[$row, 11]) -contains $p.Code) { return (Result-Err "Ten kod jest już kodem dodatkowym tego produktu. Usuń go najpierw z kolumny K (Kody dodatkowe) w Excelu.") }
                $wk = Find-CodeOwnerRow $v ([string[]]@($p.Code)) $row $true
                if ($wk -gt 0) {
                    $kto = Clean-Text $v[$wk, 2]
                    if ($kto -eq "") { $kto = "(bez nazwy)" }
                    return (Result-Err ("Inny produkt ma już ten kod: " + $kto + "."))
                }
            }
        }

        $zm = New-Object System.Collections.ArrayList
        if ($stara.Name -cne $p.Name) { [void]$zm.Add("nazwa") }
        if ($stara.Code -cne $p.Code) { [void]$zm.Add("kod") }
        # telefon dostaje liczby zaokraglone do 3 miejsc (Format-Num), wiec porownujemy tak samo - inaczej
        # nietknieta cena 4,5714 zostalaby "zmieniona" na 4,571
        if ([math]::Abs([math]::Round((Get-Number $v[$row, 4]), 3) - [math]::Round($p.Qty, 3)) -gt 0.0000001) { [void]$zm.Add("ilość") }
        if ($stara.Unit.ToLowerInvariant() -cne $p.Unit) { [void]$zm.Add("j.m.") }
        $vs = Get-VatPercent $v[$row, 6]
        if ($null -eq $vs -or [math]::Abs($vs - $p.Vat) -gt 0.0001) { [void]$zm.Add("VAT") }
        if ([math]::Abs([math]::Round((Get-Number $v[$row, 7]), 3) - [math]::Round($p.Price, 3)) -gt 0.0000001) { [void]$zm.Add("cena") }
        if ($zm.Count -eq 0) { return @{ Ok = $true; Busy = $false; Text = "Bez zmian." } }

        $baza = Get-P (Get-P $wb "Worksheets") "Item" @("Baza")
        $komorka = { param($kol) Get-P $baza "Range" @($kol + $row) }
        foreach ($f in $zm) {
            switch ($f) {
                "nazwa" { Set-P (& $komorka "B") "Value2" $p.Name }
                "kod"   { if ($p.Code -eq "") { $null = (& $komorka "C").ClearContents() } else { Set-P (& $komorka "C") "Value2" $p.Code } }
                "ilość" { Set-P (& $komorka "D") "Value2" ([double]$p.Qty) }
                "j.m."  { Set-P (& $komorka "E") "Value2" $p.Unit }
                "VAT"   { Set-P (& $komorka "F") "Value2" ([double]($p.Vat / 100.0)) }
                "cena"  { Set-P (& $komorka "G") "Value2" ([double]$p.Price) }
            }
        }
        # zapis pliku makrem autozapisu (jak po kazdej innej operacji); gdy go nie ma - pomijamy
        try { $null = Run-Macro $xl $wb "AutoZapis" } catch { if (Test-ComBusy $_.Exception) { } }
        return @{ Ok = $true; Busy = $false; Text = ("Zapisano zmiany w: " + $p.Name + " (" + ($zm -join ", ") + ")") }
    } @{ Row = $row; Orig = $orig; P = $p })
}

# ---------- polecenia v3.3: lista produktow dla telefonu, przypisanie kodu, zerowanie stanow ----------

# Kod z komorki Bazy jako tekst (liczba -> bez notacji naukowej).
function Get-CellCode($k) {
    if ($null -eq $k) { return "" }
    if ($k -is [double]) { return $k.ToString("0", $Inv) }
    return ([string]$k).Trim()
}

# Porcja listy produktow dla telefonu: wiersze od $from, najwyzej $LiczbaWPorcji.
# Pola kazdego produktu (po tabulatorze): wiersz, kod, nazwa, stan, j.m., cena, vat, symbol dostawcy, dodatkowe slowa.
function Get-ProductChunk([int]$from, [bool]$kody = $false) {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        $from = $a.From; $kody = $a.Kody
        if ($from -lt 2) { $from = 2 }
        $nazwy = Read-Zakres $wb ("B1:B" + $MaxWierszBazy)
        $ost = [SkanerWin32]::LastNonEmpty($nazwy)
        $sb = New-Object System.Text.StringBuilder
        $n = 0
        $next = 0
        $do = [math]::Min($from + $LiczbaWPorcji - 1, $ost)
        if ($from -le $do) {
            $zK = ($kody -and (Test-KolumnaK $wb))
            if ($zK) { $v = Read-Zakres $wb ("A" + $from + ":K" + $do) } else { $v = Read-Zakres $wb ("A" + $from + ":J" + $do) }
            for ($k = 1; $k -le ($do - $from + 1); $k++) {
                $nm = $v[$k, 2]
                if ($null -eq $nm -or ([string]$nm).Trim() -eq "") { continue }
                $i = Get-RowInfo $v $k ($from + $k - 1) $zK
                [void]$sb.Append("`t" + $i.Row + "`t" + $i.Code + "`t" + $i.Name + "`t" + $i.Stock + "`t" + $i.Unit + "`t" + $i.Price + "`t" + $i.Vat + "`t" + $i.Sym + "`t" + $i.Alias)
                if ($kody) { [void]$sb.Append("`t" + $i.Codes) }
                $n++
            }
        }
        if ($do -lt $ost) { $next = $do + 1 }
        return @{ Ok = $true; Busy = $false; Text = ""; Body = $sb.ToString(); Count = $n; Next = $next; From = $from }
    } @{ From = $from; Kody = $kody })
}

# Przypisuje kod kreskowy do istniejacego produktu (np. po zeskanowaniu kodu, ktorego nie ma w Bazie).
# Bezpieczniki: nazwa w wierszu musi byc ta, ktora widzial telefon; produkt nie moze miec juz innego kodu;
# kod nie moze nalezec do innego produktu (takze w wariancie UPC-A 12 cyfr <-> EAN-13 z zerem).
function Assign-Code([int]$row, [string]$orig, [string]$code) {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        $row = $a.Row; $orig = $a.Orig; $code = $a.Code
        if ($row -lt 2 -or $row -gt $MaxWierszBazy) { return (Result-Err "Nieprawidłowy numer produktu.") }
        $v = Read-Baza $wb
        if ($null -eq $v[$row, 2] -or ([string]$v[$row, 2]).Trim() -eq "") { return (Result-Stale "Tego produktu nie ma już w Bazie. Odświeżam listę.") }
        $zK = (([string]$v[1, 11]).Trim() -ceq "Kody dodatkowe")   # skoroszyt v22+: kolumna K "Kody dodatkowe"
        $info = Get-RowInfo $v $row 0 $zK
        if ($info.Name -cne $orig) { return (Result-Stale "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.") }
        $dod = @()
        if ($zK) { $dod = @(Get-AliasList $v[$row, 11]) }
        if ($info.Code -eq $code -or ($dod -contains $code)) { return @{ Ok = $true; Busy = $false; Text = ("Produkt już ma ten kod: " + $info.Name) } }
        $kand = @($code)
        if ($code -match '^[0-9]{12}$') { $kand += ("0" + $code) }
        if ($code -match '^0[0-9]{12}$') { $kand += $code.Substring(1) }
        $kto = Find-CodeOwnerRow $v ([string[]]$kand) $row $zK
        if ($kto -gt 0) {
            $nazwaKto = Clean-Text $v[$kto, 2]
            if ($nazwaKto -eq "") { $nazwaKto = "(bez nazwy)" }
            return (Result-Err ("Ten kod ma już inny produkt: " + $nazwaKto + "."))
        }
        $baza = Get-P (Get-P $wb "Worksheets") "Item" @("Baza")
        if ($info.Code -eq "" -and $dod.Count -eq 0) {
            # produkt bez zadnego kodu: kod glowny (kolumna C)
            Set-P (Get-P $baza "Range" @("C" + $row)) "Value2" $code
            try { $null = Run-Macro $xl $wb "AutoZapis" } catch { if (Test-ComBusy $_.Exception) { } }
            return @{ Ok = $true; Busy = $false; Text = ("Przypisano kod " + $code + " do: " + $info.Name) }
        }
        # produkt ma juz kod: nowy kod trafia do kolumny K "Kody dodatkowe" (np. kod pojedynczej sztuki, gdy w C jest kod kartonu)
        if (-not $zK) { return (Result-Err ("Ten produkt ma już kod (" + $info.Code + "), a ten plik Excela nie ma kolumny Kody dodatkowe (K). Użyj skoroszytu Szablon_magazyn_skaner_v22 (lub nowszego) albo zmień kod przez Edytuj.")) }
        if ($dod.Count -ge 10) { return (Result-Err "Ten produkt ma już 10 kodów dodatkowych (maksimum). Usuń niepotrzebne w kolumnie K w Excelu.") }
        $nowa = ((@($dod) + $code) -join ";")
        Set-P (Get-P $baza "Range" @("K" + $row)) "Value2" $nowa
        try { $null = Run-Macro $xl $wb "AutoZapis" } catch { if (Test-ComBusy $_.Exception) { } }
        return @{ Ok = $true; Busy = $false; Text = ("Dodano kod dodatkowy " + $code + " do: " + $info.Name) }
    } @{ Row = $row; Orig = $orig; Code = $code })
}

# Ile produktow ma niezerowy stan i ile to jest warte (netto, wg cen z Bazy) - do okna potwierdzenia na telefonie.
function Get-ZeroInfo {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        $v = Read-Baza $wb
        $n = 0; $wart = 0.0
        for ($r = 2; $r -le $MaxWierszBazy; $r++) {
            $d = Get-Number $v[$r, 4]
            if ($d -ne 0) { $n++; $wart += $d * (Get-Number $v[$r, 7]) }
        }
        return @{ Ok = $true; Busy = $false; Text = ""; Count = $n; Value = [math]::Round($wart, 2) }
    })
}

# Zeruje stany (kolumna Ilosc) makrem TelefonZeruj, ktore najpierw robi kopie pliku. $potwierdz = liczba pozycji, ktora
# telefon pokazal w oknie potwierdzenia - gdy sie zmienila, nic nie jest zerowane.
function Invoke-ZeroAll([int]$potwierdz) {
    return (Invoke-Xl {
        param($xl, $wb, $potwierdz)
        $wer = 0
        try { $wer = [int](Run-Macro $xl $wb "TelefonWersja") } catch { if (Test-ComBusy $_.Exception) { throw } }
        if ($wer -lt 2) { return (Result-Err "Makra w otwartym pliku są za stare do zerowania stanów. Użyj pliku Szablon_magazyn_skaner_v16 (lub nowszego).") }
        $v = Read-Baza $wb
        $n = 0
        for ($r = 2; $r -le $MaxWierszBazy; $r++) { if ((Get-Number $v[$r, 4]) -ne 0) { $n++ } }
        if ($n -ne $potwierdz) { return (Result-Err ("Stany zmieniły się od chwili pytania (teraz " + $n + " pozycji). Nic nie zerowałem - spróbuj jeszcze raz.")) }
        try { $s = [string](Run-Macro $xl $wb "TelefonZeruj") } catch {
            if (Test-ComBusy $_.Exception) { throw }
            return (Result-Err $MsgModulTelefon)
        }
        $m = Split-MacroReply $s
        if ($m.Kind -eq "OK") { return @{ Ok = $true; Busy = $false; Text = $m.Text } }
        return (Result-Err $m.Text)
    } $potwierdz)
}

# Odpowiedz makra z modulu "Telefon": "OK|tekst", "NONE|" albo "ERR|tekst".
function Split-MacroReply([string]$s) {
    $i = $s.IndexOf("|")
    if ($i -lt 0) { return @{ Kind = "ERR"; Text = (Clean-Text $s) } }
    return @{ Kind = $s.Substring(0, $i); Text = (Clean-Text $s.Substring($i + 1)) }
}

# Stan zapisu skoroszytu: Saved = "1" (zapisany) / "0" (sa niezapisane zmiany) / "" (nieznany); Last = godzina ostatniego zapisu pliku (HH:mm:ss).
function Get-SaveState($wb) {
    $s = @{ Saved = ""; Last = "" }
    try {
        $sv = Get-P $wb "Saved"
        if ($sv -eq $true) { $s.Saved = "1" } else { $s.Saved = "0" }
        $full = [string](Get-P $wb "FullName")
        if ($full -ne "" -and [System.IO.File]::Exists($full)) { $s.Last = [System.IO.File]::GetLastWriteTime($full).ToString("HH:mm:ss") }
    } catch { }
    return $s
}

# Zapisuje plik od razu makrem TelefonZapisz (przycisk "Zapisz teraz" w aplikacji).
function Invoke-Save {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        try { $s = [string](Run-Macro $xl $wb "TelefonZapisz") } catch {
            if (Test-ComBusy $_.Exception) { throw }
            return (Result-Err "Ten plik Excela nie ma funkcji zapisu z telefonu. Użyj skoroszytu Szablon_magazyn_skaner_v18 (lub nowszego).")
        }
        $m = Split-MacroReply $s
        if ($m.Kind -eq "OK") { return @{ Ok = $true; Busy = $false; Text = $m.Text } }
        return (Result-Err $m.Text)
    })
}

function Get-MacroVersion {
    $r = Invoke-Xl {
        param($xl, $wb, $a)
        try { $v = Run-Macro $xl $wb "TelefonWersja" } catch {
            if (Test-ComBusy $_.Exception) { throw }
            return @{ Ok = $true; Busy = $false; Text = "0" }
        }
        return @{ Ok = $true; Busy = $false; Text = ([string][int]$v) }
    }
    if ($r.Ok) { return [int]$r.Text }
    return 0
}

function Get-UndoInfo {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        try { $s = [string](Run-Macro $xl $wb "TelefonCofnijInfo") } catch {
            if (Test-ComBusy $_.Exception) { throw }
            return (Result-Err $MsgModulTelefon)
        }
        $m = Split-MacroReply $s
        if ($m.Kind -eq "OK") { return @{ Ok = $true; Busy = $false; Text = $m.Text } }
        if ($m.Kind -eq "NONE") { return @{ Ok = $true; Busy = $false; Text = "" } }
        return (Result-Err $m.Text)
    })
}

function Invoke-Undo {
    return (Invoke-Xl {
        param($xl, $wb, $a)
        try { $s = [string](Run-Macro $xl $wb "TelefonCofnij") } catch {
            if (Test-ComBusy $_.Exception) { throw }
            return (Result-Err $MsgModulTelefon)
        }
        $m = Split-MacroReply $s
        if ($m.Kind -eq "OK") { return @{ Ok = $true; Busy = $false; Text = $m.Text } }
        return (Result-Err $m.Text)
    })
}

# Wykrywanie komputera w sieci: telefon wysyla UDP "SKANER?", odbiornik odpowiada swoja nazwa i portem.
function Handle-Discovery([string]$msg) {
    if ($msg.Trim() -ceq "SKANER?") {
        return ("SKANER!`t" + $env:COMPUTERNAME + "`t" + $Port + "`t" + $WersjaProtokolu)
    }
    return $null
}

function Found-Reply([string]$mode, $i) {
    return ("OK`tFOUND`t" + $mode + "`t" + $i.Name + "`t" + $i.Stock + "`t" + $i.Unit + "`t" + $i.Price + "`t" + $i.Vat + "`t" + $i.Row + "`t" + $i.Code)
}

# Obsluga jednej wiadomosci z telefonu. Zwraca @{ Reply = tekst odpowiedzi; Tekst = co wpisac klawiatura albo $null }.
function Handle-Line([string]$line) {
    $out = @{ Reply = "ERR`tBłąd odbiornika."; Tekst = $null; Cmd = ""; Log = "" }

    if ([string]::IsNullOrEmpty($line)) {
        $out.Reply = "ERR`tPusta wiadomość."
        return $out
    }

    $parts = $line.Split([char[]]@('|'), 3)
    if ($parts.Count -lt 2) {
        $out.Reply = "ERR`tZły format wiadomości."
        return $out
    }

    $pin = $parts[0]
    $cmd = $parts[1]
    $out.Cmd = $cmd
    # ile mozna czekac na zajety Excel: PING i CANCEL od razu (telefon odpytuje co kilka sekund), operacje zapisujace dluzej
    $script:TmCom = 0
    $script:TmBusy = 0
    $script:UsedFast = $false
    $czekaj = $BusyWaitMs
    if ($cmd -ceq "PING" -or $cmd -ceq "CANCEL") { $czekaj = 0 }
    elseif ($cmd -ceq "QTY" -or $cmd -ceq "UNDO" -or $cmd -ceq "ADDPROD" -or $cmd -ceq "EDITPROD" -or $cmd -ceq "ASSIGNCODE" -or $cmd -ceq "ZEROALL" -or $cmd -ceq "SAVE") { $czekaj = $BusyWaitMs * 2 }
    $script:BusyUntil = [DateTime]::UtcNow.AddMilliseconds($czekaj)
    $raw = ""
    if ($parts.Count -ge 3) { $raw = $parts[2] }
    $payload = $raw.Trim()

    if ($pin -cne $Haslo) {
        $out.Reply = "ERR`tZły PIN."
        Write-Host ((Stamp) + "  odrzucono: zly PIN") -ForegroundColor Yellow
        return $out
    }

    # wspolna obsluga wyniku operacji na Excelu (Ok / Busy / blad)
    $finish = {
        param($res, [string]$okReply, [string]$logOk)
        if ($res.Ok) {
            Write-Host ((Stamp) + "  " + $logOk) -ForegroundColor Green
            return $okReply
        }
        if ($res.Busy) {
            Write-Host ((Stamp) + "  Excel zajety - polecenie " + $cmd + " nie wykonane") -ForegroundColor Yellow
            return "BUSY`tEXCEL"
        }
        Write-Host ((Stamp) + "  " + $cmd + " nie wykonane: " + $res.Text) -ForegroundColor Yellow
        return ("ERR`t" + $res.Text)
    }

    if ($cmd -ceq "PING") {
        $status = "COM"
        $sheet = "NONE"
        $mac = 0
        # stan zapisu pliku (od protokolu 7): zapisany 1/0, godzina ostatniego zapisu, ile operacji z telefonu czeka na zapis
        $sv = ""; $lastSave = ""
        $ctx = Get-ContextFast ""
        if ($null -ne $ctx) {
            if ($ctx.Status -eq "NOCOM") { $status = "NOCOM" } elseif ($ctx.Sheet -ne "") { $sheet = $ctx.Sheet }
            if ($status -eq "COM" -and $ctx.Status -ne "BUSY") {
                $sv = $ctx.Saved; $lastSave = $ctx.Last
                if ($sv -eq "1") { $script:OpsBezZapisu = 0 }
                if ($payload -ceq "FULL") { $mac = $ctx.Ver }
            }
        } else {
            $ctx = Get-Context ""
            if ($ctx.Status -eq "NOCOM") { $status = "NOCOM" } elseif ($ctx.Sheet -ne "") { $sheet = $ctx.Sheet }
            if ($payload -ceq "FULL" -and $status -eq "COM") { $mac = Get-MacroVersion }
            if ($status -eq "COM" -and $ctx.Status -ne "BUSY") {
                $rs = Invoke-Xl { param($xl, $wb, $a) return @{ Ok = $true; Busy = $false; Text = ""; S = (Get-SaveState $wb) } }
                if ($rs.Ok) {
                    $sv = $rs.S.Saved; $lastSave = $rs.S.Last
                    if ($sv -eq "1") { $script:OpsBezZapisu = 0 }
                }
            }
        }
        $out.Reply = "OK`tPING`t" + $status + "`t" + $sheet + "`t" + $WersjaProtokolu + "`t" + $mac + "`t" + $sv + "`t" + $lastSave + "`t" + $script:OpsBezZapisu
        if ($payload -ceq "FULL") { Write-Host ((Stamp) + "  test polaczenia z telefonu: " + $ctx.Status) -ForegroundColor Green }
        return $out
    }

    if ($cmd -ceq "SCAN") {
        if ($payload -notmatch '^[0-9A-Za-z .\-_/]{1,64}$') {
            $out.Reply = "ERR`tKod zawiera niedozwolone znaki."
            Write-Host ((Stamp) + "  odrzucono kod z niedozwolonymi znakami") -ForegroundColor Yellow
            return $out
        }
        $ctx = Get-ContextFast $payload
        if ($null -eq $ctx) { $ctx = Get-Context $payload }
        $tekst = $null
        switch ($ctx.Status) {
            "BUSY"     { $out.Reply = "BUSY`tEXCEL";   Write-Host ((Stamp) + "  Excel zajety - nie wpisano: " + $payload) -ForegroundColor Yellow }
            "WAITING"  { $out.Reply = "BUSY`tWAITING"; Write-Host ((Stamp) + "  kursor czeka w polu Ilosc - nie wpisano: " + $payload) -ForegroundColor Yellow }
            "FOCUS"    { $out.Reply = "BUSY`tFOCUS";   Write-Host ((Stamp) + "  aktywne inne okno niz Excel - nie wpisano: " + $payload) -ForegroundColor Yellow }
            "FOUND"    {
                $out.Reply = "OK`tFOUND`t" + $ctx.Mode + "`t" + $ctx.Name + "`t" + $ctx.Stock + "`t" + $ctx.Unit + "`t" + $ctx.Price + "`t" + $ctx.Vat + "`t" + $ctx.Row + "`t" + $ctx.Code
                if ($ctx.Mode -ne "NEWPROD") {   # w trybie NEWPROD (arkusz Nowy produkt) kodu nie wpisujemy
                    $tekst = $ctx.Code
                    if ($tekst -eq "") { $tekst = $payload }   # produkt bez kodu w kolumnie C (ma tylko kody dodatkowe): Excel znajdzie go po zeskanowanym kodzie
                }
                Write-Host ((Stamp) + "  znaleziono: " + $ctx.Name + "  (stan " + $ctx.Stock + " " + $ctx.Unit + ")")
            }
            "NOTFOUND" {
                # v3: nic nie wpisujemy - telefon pyta, czy dodac nowy produkt (komunikat w Excelu nie wyskakuje)
                $out.Reply = "OK`tNOTFOUND`t" + $ctx.Mode
                Write-Host ((Stamp) + "  nie ma w bazie: " + $payload) -ForegroundColor Yellow
            }
            default    {
                $out.Reply = "OK`tTYPED"
                $tekst = $payload
                Write-Host ((Stamp) + "  wpisuje (bez podgladu produktu): " + $payload)
            }
        }
        if ($null -ne $tekst -and $DodajEnter) { $tekst = $tekst + "{ENTER}" }
        $out.Tekst = $tekst
        return $out
    }

    if ($cmd -ceq "QTY") {
        $q = 0.0
        $okNum = [double]::TryParse($payload, [System.Globalization.NumberStyles]::Float, $Inv, [ref]$q)
        if ((-not $okNum) -or $q -le 0) {
            $out.Reply = "ERR`tNieprawidłowa ilość."
            return $out
        }
        $res = Set-Quantity $q
        if ($res.Ok) {
            $out.Reply = "OK`tDONE`t" + $res.Text
            $script:OpsBezZapisu++
            $out.Log = "ILOSC   " + $res.Text + "   [pole B3: " + $res.Item + "]"
            Write-Host ((Stamp) + "  ilosc z telefonu: " + $q + "  ->  " + $res.Text) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
            Write-Host ((Stamp) + "  Excel zajety - nie wstawiono ilosci") -ForegroundColor Yellow
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  ilosc nie przyjeta: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "CANCEL") {
        Clear-Scan
        $out.Reply = "OK`tCANCELED"
        Write-Host ((Stamp) + "  anulowano oczekujacy kod")
        return $out
    }

    if ($cmd -ceq "MODE") {
        if ($payload -cne "ADD" -and $payload -cne "REMOVE" -and $payload -cne "NEWPROD") { $out.Reply = "ERR`tNieznany tryb."; return $out }
        $res = Switch-Mode $payload
        $out.Reply = & $finish $res ("OK`tMODE`t" + $payload) ("przelaczono tryb: " + $payload)
        return $out
    }

    if ($cmd -ceq "SEARCH") {
        if ($payload.Length -lt 2) { $out.Reply = "ERR`tWpisz co najmniej 2 znaki."; return $out }
        if ($payload.Length -gt 60 -or $payload -match '[\x00-\x1f]') { $out.Reply = "ERR`tNieprawidłowy tekst szukania."; return $out }
        $res = Find-Products $payload
        if ($res.Ok) {
            $sb = New-Object System.Text.StringBuilder
            [void]$sb.Append("OK`tLIST`t" + $res.Total)
            foreach ($i in $res.Items) {
                [void]$sb.Append("`t" + $i.Row + "`t" + $i.Name + "`t" + $i.Stock + "`t" + $i.Unit + "`t" + $i.Price + "`t" + $i.Vat)
            }
            $out.Reply = $sb.ToString()
            Write-Host ((Stamp) + "  szukanie '" + $payload + "': " + $res.Total + " wynikow") -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
        }
        return $out
    }

    if ($cmd -ceq "SELECT") {
        # numer wiersza, a od wersji 3.3 takze <tab> nazwa produktu (sprawdzana w Bazie - lista na telefonie mogla sie zestarzec)
        $row = 0
        $sf = $raw.Split([char[]]@("`t"))
        $nazwaSel = $null
        if ($sf.Count -ge 2) { $nazwaSel = $sf[1].Trim() }
        if (-not [int]::TryParse($sf[0].Trim(), [ref]$row)) { $out.Reply = "ERR`tNieprawidłowy numer produktu."; return $out }
        $res = Select-ProductFast $row $nazwaSel
        if ($null -eq $res) {
            $ctx = Get-Context ""
            if ($ctx.Status -eq "BUSY") { $out.Reply = "BUSY`tEXCEL"; return $out }
            if ($ctx.Status -eq "WAITING") { $out.Reply = "BUSY`tWAITING"; return $out }
            $res = Pick-Product $row $nazwaSel
        }
        if ($res.Waiting -eq $true) { $out.Reply = "BUSY`tWAITING"; return $out }
        if ($res.Ok) {
            $out.Reply = Found-Reply $res.Mode $res.Info
            Write-Host ((Stamp) + "  wybrano z listy: " + $res.Info.Name) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } elseif ($res.Stale -eq $true) {
            $out.Reply = "OK`tSTALE`t" + $res.Text
            Write-Host ((Stamp) + "  wybor odrzucony (lista na telefonie nieaktualna)") -ForegroundColor Yellow
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  wybor nie wykonany: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "LISTALL") {
        $from = 2
        $kody = $false
        $lf = $payload.Split([char[]]@("`t"))
        if ($lf.Count -ge 2 -and $lf[1].Trim() -ceq "8") { $kody = $true }   # protokol 8: telefon chce tez kody dodatkowe (10. pole produktu)
        if ($payload -ne "" -and $lf[0].Trim() -ne "" -and -not [int]::TryParse($lf[0].Trim(), [ref]$from)) { $out.Reply = "ERR`tNieprawidłowy numer wiersza."; return $out }
        $res = Get-ProductChunk $from $kody
        if ($res.Ok) {
            $out.Reply = "OK`tPLIST`t" + $res.From + "`t" + $res.Next + "`t" + $res.Count + $res.Body
            Write-Host ((Stamp) + "  lista produktow dla telefonu: " + $res.Count + " (od wiersza " + $res.From + ")") -ForegroundColor DarkGray
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
        }
        return $out
    }

    if ($cmd -ceq "ASSIGNCODE") {
        # wiersz <tab> nazwa produktu <tab> kod
        $f = $raw.Split([char[]]@("`t"))
        if ($f.Count -ne 3) { $out.Reply = "ERR`tNieprawidłowe dane."; return $out }
        $row = 0
        if (-not [int]::TryParse($f[0].Trim(), [ref]$row)) { $out.Reply = "ERR`tNieprawidłowy numer produktu."; return $out }
        $kod = $f[2].Trim()
        if ($kod -notmatch '^[0-9A-Za-z .\-_/]{1,64}$') { $out.Reply = "ERR`tKod zawiera niedozwolone znaki."; return $out }
        $res = Assign-Code $row $f[1].Trim() $kod
        if ($res.Ok) {
            $out.Reply = "OK`tASSIGNED`t" + $res.Text
            $script:OpsBezZapisu++
            $out.Log = "KOD   " + $res.Text + "   [wiersz " + $row + "; kod=" + $kod + "]"
            Write-Host ((Stamp) + "  " + $res.Text) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } elseif ($res.Stale -eq $true) {
            $out.Reply = "OK`tSTALE`t" + $res.Text
            Write-Host ((Stamp) + "  przypisanie kodu odrzucone (lista na telefonie nieaktualna)") -ForegroundColor Yellow
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  kod nie przypisany: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "SAVE") {
        $res = Invoke-Save
        if ($res.Ok) {
            $out.Reply = "OK`tSAVED`t" + $res.Text
            $script:OpsBezZapisu = 0
            $out.Log = "ZAPIS   " + $res.Text
            Write-Host ((Stamp) + "  zapis pliku z telefonu: " + $res.Text) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
            Write-Host ((Stamp) + "  Excel zajety - nie zapisano pliku") -ForegroundColor Yellow
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  zapis pliku nie wykonany: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "ZEROINFO") {
        $res = Get-ZeroInfo
        if ($res.Ok) {
            $out.Reply = "OK`tZEROINFO`t" + $res.Count + "`t" + $res.Value.ToString("0.00", $Inv)
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
        }
        return $out
    }

    if ($cmd -ceq "ZEROALL") {
        $n = 0
        if (-not [int]::TryParse($payload, [ref]$n) -or $n -lt 0) { $out.Reply = "ERR`tBrak potwierdzenia."; return $out }
        $res = Invoke-ZeroAll $n
        if ($res.Ok) {
            $out.Reply = "OK`tZEROED`t" + $res.Text
            $script:OpsBezZapisu = 0
            $out.Log = "ZEROWANIE STANOW   " + $res.Text
            Write-Host ((Stamp) + "  ZEROWANIE STANOW z telefonu: " + $res.Text) -ForegroundColor Yellow
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  zerowanie stanow nie wykonane: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "ADDPROD") {
        # kod <tab> nazwa <tab> ilosc <tab> j.m <tab> VAT% <tab> cena  (kod moze byc pusty - dlatego bez Trim)
        $f = $raw.Split([char[]]@("`t"))
        if ($f.Count -ne 6) { $out.Reply = "ERR`tNieprawidłowe dane produktu."; return $out }
        $qty = 0.0; $vat = 0.0; $price = 0.0
        $ok1 = [double]::TryParse($f[2].Trim(), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$qty)
        $ok2 = [double]::TryParse($f[4].Trim(), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$vat)
        $ok3 = [double]::TryParse($f[5].Trim(), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$price)
        if (-not ($ok1 -and $ok2 -and $ok3)) { $out.Reply = "ERR`tIlość, VAT i cena muszą być liczbami."; return $out }
        if ($f[1] -match '[\x00-\x1f]') { $out.Reply = "ERR`tNazwa zawiera niedozwolone znaki."; return $out }
        $p = @{
            Code  = $f[0].Trim()
            Name  = $f[1].Trim()
            Qty   = $qty
            Unit  = $f[3].Trim().ToLowerInvariant()
            Vat   = $vat
            Price = $price
        }
        $blad = Test-NewProduct $p
        if ($null -ne $blad) {
            $out.Reply = "ERR`t" + $blad
            Write-Host ((Stamp) + "  nowy produkt odrzucony: " + $blad) -ForegroundColor Yellow
            return $out
        }
        $res = Add-Product $p
        if ($res.Ok) {
            $t = $res.Text
            if ($t -eq "") { $t = "Dodano do bazy: " + $p.Name }
            $out.Reply = "OK`tADDED`t" + $t
            $script:OpsBezZapisu++
            $out.Log = "NOWY PRODUKT   " + $t + "   [kod=" + $p.Code + "; nazwa=" + $p.Name + "; ilosc=" + $p.Qty.ToString("0.###", $Inv) + "; j.m.=" + $p.Unit + "; VAT=" + $p.Vat.ToString("0.##", $Inv) + "%; cena=" + $p.Price.ToString("0.00", $Inv) + "]"
            Write-Host ((Stamp) + "  nowy produkt z telefonu: " + $p.Name) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
            Write-Host ((Stamp) + "  Excel zajety - nie dodano produktu") -ForegroundColor Yellow
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  nowy produkt nie dodany: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "GETPROD") {
        $row = 0
        if (-not [int]::TryParse($payload, [ref]$row)) { $out.Reply = "ERR`tNieprawidłowy numer produktu."; return $out }
        $res = Get-Product $row
        if ($res.Ok) {
            $i = $res.Info
            $out.Reply = "OK`tPRODUCT`t" + $i.Row + "`t" + $i.Code + "`t" + $i.Name + "`t" + $i.Stock + "`t" + $i.Unit + "`t" + $i.Price + "`t" + $i.Vat
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
        }
        return $out
    }

    if ($cmd -ceq "EDITPROD") {
        # wiersz <tab> dotychczasowa nazwa <tab> kod <tab> nazwa <tab> ilosc <tab> j.m <tab> VAT% <tab> cena
        $f = $raw.Split([char[]]@("`t"))
        if ($f.Count -ne 8) { $out.Reply = "ERR`tNieprawidłowe dane produktu."; return $out }
        $row = 0
        if (-not [int]::TryParse($f[0].Trim(), [ref]$row)) { $out.Reply = "ERR`tNieprawidłowy numer produktu."; return $out }
        $qty = 0.0; $vat = 0.0; $price = 0.0
        $ok1 = [double]::TryParse($f[4].Trim(), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$qty)
        $ok2 = [double]::TryParse($f[6].Trim(), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$vat)
        $ok3 = [double]::TryParse($f[7].Trim(), [System.Globalization.NumberStyles]::Float, $Inv, [ref]$price)
        if (-not ($ok1 -and $ok2 -and $ok3)) { $out.Reply = "ERR`tIlość, VAT i cena muszą być liczbami."; return $out }
        if ($f[3] -match '[\x00-\x1f]') { $out.Reply = "ERR`tNazwa zawiera niedozwolone znaki."; return $out }
        $p = @{
            Code  = $f[2].Trim()
            Name  = $f[3].Trim()
            Qty   = $qty
            Unit  = $f[5].Trim().ToLowerInvariant()
            Vat   = $vat
            Price = $price
        }
        $blad = Test-NewProduct $p
        if ($null -ne $blad) {
            $out.Reply = "ERR`t" + $blad
            Write-Host ((Stamp) + "  edycja odrzucona: " + $blad) -ForegroundColor Yellow
            return $out
        }
        $res = Edit-Product $row $f[1].Trim() $p
        if ($res.Ok) {
            $out.Reply = "OK`tEDITED`t" + $res.Text
            $script:OpsBezZapisu++
            $out.Log = "EDYCJA   " + $res.Text + "   [wiersz " + $row + "; kod=" + $p.Code + "; nazwa=" + $p.Name + "; ilosc=" + $p.Qty.ToString("0.###", $Inv) + "; j.m.=" + $p.Unit + "; VAT=" + $p.Vat.ToString("0.##", $Inv) + "%; cena=" + $p.Price.ToString("0.00", $Inv) + "]"
            Write-Host ((Stamp) + "  edycja z telefonu: " + $res.Text) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
            Write-Host ((Stamp) + "  Excel zajety - nie zapisano edycji") -ForegroundColor Yellow
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  edycja nie zapisana: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    if ($cmd -ceq "UNDOINFO") {
        $res = Get-UndoInfo
        if ($res.Ok) {
            if ($res.Text -eq "") { $out.Reply = "OK`tNOUNDO" } else { $out.Reply = "OK`tUNDOINFO`t" + $res.Text }
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
        }
        return $out
    }

    if ($cmd -ceq "UNDO") {
        $res = Invoke-Undo
        if ($res.Ok) {
            $out.Reply = "OK`tUNDONE`t" + $res.Text
            $script:OpsBezZapisu++
            $out.Log = "COFNIECIE   " + $res.Text
            Write-Host ((Stamp) + "  cofnieto z telefonu: " + $res.Text) -ForegroundColor Green
        } elseif ($res.Busy) {
            $out.Reply = "BUSY`tEXCEL"
        } else {
            $out.Reply = "ERR`t" + $res.Text
            Write-Host ((Stamp) + "  cofniecie nie wykonane: " + $res.Text) -ForegroundColor Yellow
        }
        return $out
    }

    $out.Reply = "ERR`tNieznane polecenie."
    return $out
}

# Czas polecenia: w konsoli (szary; zolty, gdy dlugo) i w pliku odbiornik-czasy.txt obok odbiornika.
# razem = od odebrania polecenia do wyslania odpowiedzi; excel = ile z tego to wywolania Excela (z czekaniem na zajety Excel);
# klawisze = wpisanie kodu w Excela PO odpowiedzi (telefon na to nie czeka).
$PlikCzasow = $null
try { if ($PSScriptRoot) { $PlikCzasow = Join-Path $PSScriptRoot "odbiornik-czasy.txt" } } catch { }
function Write-Czas([string]$cmd, [long]$razem, [long]$excel, [long]$czekanie, [long]$klawisze) {
    if ($cmd -eq "" -or $cmd -ceq "CANCEL") { return }
    if ($cmd -ceq "PING" -and $razem -lt 500) { return }     # szybkie odpytywanie telefonu nie zasmieca okna; wolne (od 0,5 s) jest widoczne
    $t = "czas " + $cmd + ": " + $razem + " ms (Excel " + $excel + " ms"
    if ($script:UsedFast) { $t += ", szybkie makro" }
    if ($czekanie -gt 0) { $t += ", w tym czekanie na zajety Excel " + $czekanie + " ms" }
    if ($klawisze -gt 0) { $t += "; wpisanie klawiszy po odpowiedzi " + $klawisze + " ms" }
    $t += ")"
    $kolor = "DarkGray"
    if ($razem -ge 1500) { $kolor = "Yellow" }
    Write-Host ((Stamp) + "  " + $t) -ForegroundColor $kolor
    if ($ZapisujCzasy -and $null -ne $PlikCzasow) {
        try { Add-Content -LiteralPath $PlikCzasow -Value ((Get-Date -Format "yyyy-MM-dd HH:mm:ss") + "  " + $t) -Encoding UTF8 } catch { }
    }
}

# Dziennik operacji z telefonu: kazda zmiana danych (ilosc, nowy produkt, edycja, kod, cofniecie, zerowanie, zapis) trafia od razu
# do pliku tekstowego. Excel zapisuje plik z opoznieniem, wiec po awarii Excela tu mozna sprawdzic, co jeszcze nie zdazylo sie zapisac.
$PlikDziennika = $null
try { if ($PSScriptRoot) { $PlikDziennika = Join-Path $PSScriptRoot "odbiornik-dziennik.txt" } } catch { }
$script:DziennikOstrzezono = $false
function Write-Dziennik([string]$tekst) {
    if (-not $ZapisujDziennik -or [string]::IsNullOrEmpty($tekst) -or $null -eq $PlikDziennika) { return }
    try {
        Add-Content -LiteralPath $PlikDziennika -Value ((Get-Date -Format "yyyy-MM-dd HH:mm:ss") + "  " + $tekst) -Encoding UTF8 -ErrorAction Stop
    } catch {
        if (-not $script:DziennikOstrzezono) {
            $script:DziennikOstrzezono = $true
            Write-Host ("UWAGA: nie mozna zapisac dziennika operacji (" + $PlikDziennika + "): " + $_.Exception.Message) -ForegroundColor Red
        }
    }
}

# Testy automatyczne wczytuja tylko funkcje (bez uruchamiania nasluchu).
if ($env:SKANER_NOLOOP -eq "1") { return }

# ---------- start ----------

try { [void][SkanerConsole]::WylaczQuickEdit() } catch { }

$listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Any, $Port)
try {
    $listener.Start()
} catch {
    Write-Host ""
    Write-Host "BLAD: nie mozna uruchomic nasluchu na porcie $Port." -ForegroundColor Red
    Write-Host $_.Exception.Message
    Write-Host "Moze dziala juz drugi odbiornik? Zamknij go i uruchom ponownie."
    exit 1
}

# wykrywanie komputera przez telefon (UDP); gdy sie nie uda, reszta dziala normalnie (adres IP wpisuje sie recznie)
$udp = $null
try {
    $udp = New-Object System.Net.Sockets.UdpClient($PortWykrywania)
} catch {
    Write-Host ("Uwaga: wykrywanie komputera przez telefon wylaczone (port UDP " + $PortWykrywania + " zajety).") -ForegroundColor Yellow
}

Write-Host ""
Write-Host "=== ODBIORNIK SKANERA DO EXCELA (v3.4.0) - DZIALA ===" -ForegroundColor Green
Write-Host ""
Write-Host ("Nazwa tego komputera (pokaze sie w telefonie po wcisnieciu 'Znajdz komputer'): " + $env:COMPUTERNAME) -ForegroundColor Cyan
Write-Host ""
Write-Host "Gdyby wykrywanie nie dzialalo, wpisz w aplikacji jeden z adresow (ten z Twojej sieci Wi-Fi):"
try {
    Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
        Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" } |
        ForEach-Object { Write-Host ("     " + $_.IPAddress + "     (" + $_.InterfaceAlias + ")") -ForegroundColor Cyan }
} catch {
    Write-Host "     (nie udalo sie odczytac adresu - otworz CMD i wpisz: ipconfig)"
}
Write-Host ""
Write-Host "Port: $Port    PIN: $Haslo"
Write-Host ""
Write-Host "Otworz plik w Excelu, kliknij pole B3 w arkuszu Skanowanie (lub Usuwanie) i skanuj."
Write-Host "To okno mozesz zminimalizowac (klikniecie w nie nie zatrzymuje juz odbierania)."
Write-Host "Aby zakonczyc: zamknij to okno."
Write-Host ""

Write-Dziennik "START odbiornika 3.4.0"
try { if ($null -ne $PlikCzasow -and (Test-Path -LiteralPath $PlikCzasow) -and (Get-Item -LiteralPath $PlikCzasow).Length -gt 400000) { Remove-Item -LiteralPath $PlikCzasow -Force } } catch { }

# ---------- petla glowna ----------

while ($true) {
    # zapytania "gdzie jest komputer?" od telefonu
    if ($null -ne $udp) {
        try {
            while ($udp.Available -gt 0) {
                $ep = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)
                $bytesIn = $udp.Receive([ref]$ep)
                $msgIn = [System.Text.Encoding]::UTF8.GetString($bytesIn)
                $odp = Handle-Discovery $msgIn
                if ($null -ne $odp) {
                    $bytesOut = (New-Object System.Text.UTF8Encoding($false)).GetBytes($odp)
                    [void]$udp.Send($bytesOut, $bytesOut.Length, $ep)
                    Write-Host ((Stamp) + "  telefon szuka komputera (" + $ep.Address + ") - odpowiedziano") -ForegroundColor DarkGray
                }
            }
        } catch { }
    }

    if (-not $listener.Pending()) {
        Start-Sleep -Milliseconds 15
        continue
    }

    $client = $listener.AcceptTcpClient()
    $stream = $null
    $res    = @{ Reply = "ERR`tBłąd odbiornika."; Tekst = $null; Cmd = ""; Log = "" }
    $msCmd  = 0; $msXl = 0; $msBusy = 0

    try {
        $client.ReceiveTimeout = 2000
        $client.SendTimeout    = 8000
        $stream = $client.GetStream()
        $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
        $line   = $reader.ReadLine()
        $swCmd  = [System.Diagnostics.Stopwatch]::StartNew()
        $res    = Handle-Line $line
        $msCmd  = $swCmd.ElapsedMilliseconds
        $msXl   = [long]$script:TmCom
        $msBusy = [long]$script:TmBusy
    } catch {
        Write-Host ("Blad obslugi polaczenia: " + $_.Exception.Message) -ForegroundColor Yellow
    }

    # Najpierw odpowiedz telefonowi, potem wpisz kod (Excel moze byc chwilowo zajety).
    try {
        if ($null -ne $stream) {
            $bytes = (New-Object System.Text.UTF8Encoding($false)).GetBytes($res.Reply + "`n")
            $stream.Write($bytes, 0, $bytes.Length)
            $stream.Flush()
        }
    } catch { }
    try { $client.Close() } catch { }

    try { Write-Dziennik ([string]$res.Log) } catch { }

    $msKeys = 0
    if ($null -ne $res.Tekst) {
        $swKeys = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            [System.Windows.Forms.SendKeys]::SendWait($res.Tekst)
        } catch {
            Write-Host ("Nie udalo sie wpisac kodu: " + $_.Exception.Message) -ForegroundColor Red
        }
        $msKeys = $swKeys.ElapsedMilliseconds
    }
    try { Write-Czas ([string]$res.Cmd) $msCmd $msXl $msBusy $msKeys } catch { }
}
