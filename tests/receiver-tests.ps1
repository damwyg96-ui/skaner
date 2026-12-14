# Testy odbiornika - uruchamiane w Windows PowerShell 5.1 (tak jak u uzytkownika).
# Excel jest zastapiony atrapa (obiekty PowerShell z tym samym modelem: ActiveSheet, ActiveCell, Range, Value2...).
$ErrorActionPreference = "Stop"
$env:SKANER_NOLOOP = "1"
$global:Pass = 0
$global:Fail = 0

function global:Check($name, $actual, $expected) {
    if ($actual -ceq $expected) {
        $global:Pass++
        Write-Output ("PASS  " + $name)
    } else {
        $global:Fail++
        Write-Output ("FAIL  " + $name)
        Write-Output ("      oczekiwano: [" + $expected + "]")
        Write-Output ("      jest:       [" + $actual + "]")
    }
}

$recv = Join-Path $PSScriptRoot "..\odbiornik\odbiornik.ps1"

# --- 0. skladnia ---
$tokens = $null; $errs = $null
[void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path $recv).Path, [ref]$tokens, [ref]$errs)
Check "skladnia odbiornik.ps1 (bledy parsera)" $errs.Count 0
if ($errs.Count -gt 0) { $errs | ForEach-Object { Write-Output ("      " + $_.Message + " @ linia " + $_.Extent.StartLineNumber) } }

. $recv

# --- atrapa Excela: PRAWDZIWE obiekty .NET (a nie PowerShellowe), bo odbiornik czyta je przez InvokeMember,
# tak samo jak prawdziwy Excel (COM). Zajety Excel = wlasciwosci i metody rzucaja COMException z kodem HRESULT.
Add-Type @"
using System;
using System.Collections;
using System.Globalization;
using System.Runtime.InteropServices;

public class FakeState {
    public string ActiveSheetName = "Skanowanie";
    public int Row = 3;
    public int Col = 2;
    public long Hwnd = 0;
    public bool RefuseQty = false;
    public int BusyHr = 0;            // != 0: kazde wywolanie zglasza ten blad (Excel zajety)
    public bool BusyOnBaza = false;   // zajety dopiero przy odczycie zakresu Bazy
    public bool BusyOnSetC3 = false;  // zajety dopiero przy wpisywaniu ilosci
    public int BusyCode = -2147418111;
    public Hashtable Cells = new Hashtable();
    public Array Baza = Array.CreateInstance(typeof(object), new int[] { 3000, 8 }, new int[] { 1, 1 });

    public void Check() {
        if (BusyHr != 0) throw new COMException("Call was rejected by callee", BusyHr);
    }

    public void Macro(string sheet, object qtyObj) {
        if (RefuseQty) return;
        double qty = Convert.ToDouble(qtyObj, CultureInfo.InvariantCulture);
        string code = Convert.ToString(Cells[sheet + "!B3"], CultureInfo.InvariantCulture);
        int found = 0;
        for (int r = 2; r <= 3000; r++) {
            object k = Baza.GetValue(r, 3);
            if (k == null) continue;
            string ks = (k is double) ? ((double)k).ToString("0", CultureInfo.InvariantCulture) : Convert.ToString(k, CultureInfo.InvariantCulture);
            if (ks == code) { found = r; break; }
        }
        if (found == 0) return;
        double stan = Convert.ToDouble(Baza.GetValue(found, 4), CultureInfo.InvariantCulture);
        double nowy; string verb;
        if (sheet == "Usuwanie") { nowy = stan - qty; verb = "Usunieto"; } else { nowy = stan + qty; verb = "Dodano"; }
        Baza.SetValue((object)nowy, found, 4);
        Cells[sheet + "!B18"] = verb + " " + qty.ToString("0.###", CultureInfo.InvariantCulture) + " szt. do: " + Convert.ToString(Baza.GetValue(found, 2)) +
            " (bylo " + stan.ToString("0.###", CultureInfo.InvariantCulture) + ", jest " + nowy.ToString("0.###", CultureInfo.InvariantCulture) + ")";
        Cells[sheet + "!B3"] = null;
        Cells[sheet + "!C3"] = null;
        Row = 3; Col = 2;
    }
}

public class FakeRange {
    private FakeState st; private string sheet; private string addr;
    public FakeRange(FakeState s, string sh, string a) { st = s; sheet = sh; addr = a; }
    public object Value2 {
        get {
            st.Check();
            if (addr.StartsWith("A1:H")) {
                if (st.BusyOnBaza) throw new COMException("Call was rejected by callee", st.BusyCode);
                return st.Baza;
            }
            return st.Cells[sheet + "!" + addr];
        }
        set {
            st.Check();
            if (st.BusyOnSetC3 && addr == "C3") throw new COMException("Call was rejected by callee", st.BusyCode);
            st.Cells[sheet + "!" + addr] = value;
            if (addr == "C3") st.Macro(sheet, value);
        }
    }
    public int Row { get { st.Check(); return st.Row; } }
    public int Column { get { st.Check(); return st.Col; } }
    public object ClearContents() { st.Check(); st.Cells[sheet + "!" + addr] = null; return true; }
    public object Select() { st.Check(); if (addr == "B3") { st.Row = 3; st.Col = 2; } return true; }
}

public class FakeSheet {
    private FakeState st; private string name;
    public FakeSheet(FakeState s, string n) { st = s; name = n; }
    public string Name { get { st.Check(); return name; } }
    public FakeRange Range(string addr) { st.Check(); return new FakeRange(st, name, addr); }
}

public class FakeSheets {
    private FakeState st;
    public FakeSheets(FakeState s) { st = s; }
    public FakeSheet Item(string n) {
        st.Check();
        if (n == "Baza" || n == "Skanowanie" || n == "Usuwanie" || n == "Historia") return new FakeSheet(st, n);
        throw new COMException("Subscript out of range", -2146827864);
    }
}

public class FakeWorkbook {
    private FakeState st;
    public FakeWorkbook(FakeState s) { st = s; }
    public string Name { get { st.Check(); return "magazyn.xlsm"; } }
    public FakeSheets Worksheets { get { st.Check(); return new FakeSheets(st); } }
}

public class FakeWorkbooks {
    private FakeState st;
    public FakeWorkbooks(FakeState s) { st = s; }
    public int Count { get { st.Check(); return 1; } }
    public FakeWorkbook Item(int i) { st.Check(); return new FakeWorkbook(st); }
}

public class FakeExcel {
    public FakeState State;
    public FakeExcel(FakeState s) { State = s; }
    public long Hwnd { get { State.Check(); return State.Hwnd; } }
    public FakeWorkbook ActiveWorkbook { get { State.Check(); return new FakeWorkbook(State); } }
    public FakeWorkbooks Workbooks { get { State.Check(); return new FakeWorkbooks(State); } }
    public FakeSheet ActiveSheet { get { State.Check(); return new FakeSheet(State, State.ActiveSheetName); } }
    public FakeRange ActiveCell { get { State.Check(); return new FakeRange(State, State.ActiveSheetName, "ACTIVE"); } }
}
"@

function global:New-FakeExcel {
    param([string]$ActiveSheet = "Skanowanie", [int]$Row = 3, [int]$Col = 2)
    $st = New-Object FakeState
    $st.ActiveSheetName = $ActiveSheet
    $st.Row = $Row
    $st.Col = $Col
    $st.Hwnd = [int64][SkanerWin32]::GetForegroundWindow().ToInt64()
    # tablica 2D indeksowana od 1 - tak jak zwraca Excel (Range.Value2)
    $rows = @(
        @(2, "SOKOŁÓW PARÓWKI", "5900000000017", 25.0, "szt.", 0.05, 4.5),
        @(3, "BANANY", $null, 1.5, "kg", 0.05, 5.99),
        @(4, "SER ŻÓŁTY", "0123456789012", 10.0, "szt.", 0.23, 12.5),
        @(5, "MLEKO", 5901234123457.0, 3.0, "l", 0.08, 3.2),
        @(6, "CHLEB", "5900000000024", 7.0, "szt.", "5%", 4.0)
    )
    foreach ($rw in $rows) {
        for ($c = 1; $c -le 6; $c++) { $st.Baza.SetValue($rw[$c], [int]$rw[0], $c + 1) }
    }
    return (New-Object FakeExcel -ArgumentList $st)
}

function global:Get-Excel { return $global:FakeXl }

function global:T([string]$line) { return (Handle-Line $line) }

$code = "5900000000017"
$tab = "`t"

# --- 1. polecenia podstawowe ---
$global:FakeXl = New-FakeExcel
Check "zly PIN"                  (T "9999|PING|").Reply ("ERR" + $tab + "Zły PIN.")
Check "pusta wiadomosc"          (T "").Reply ("ERR" + $tab + "Pusta wiadomość.")
Check "zly format"               (T "abc").Reply ("ERR" + $tab + "Zły format wiadomości.")
Check "nieznane polecenie"       (T "1234|FOO|x").Reply ("ERR" + $tab + "Nieznane polecenie.")
Check "PING z Excelem"           (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM")
$global:FakeXl = $null
Check "PING bez Excela"          (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "NOCOM")

# --- 2. skan: bez Excela ---
$r = T "1234|SCAN|$code"
Check "SCAN bez Excela - odpowiedz"  $r.Reply ("OK" + $tab + "TYPED")
Check "SCAN bez Excela - wpisanie"   $r.Tekst ($code + "{ENTER}")

# --- 3. skan: z Excelem ---
$global:FakeXl = New-FakeExcel
$r = T "1234|SCAN|$code"
Check "SCAN znaleziony - odpowiedz" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")
Check "SCAN znaleziony - wpisanie"  $r.Tekst ($code + "{ENTER}")

$r = T "1234|SCAN|123456789012"
Check "SCAN UPC-A 12 cyfr dopasowany do EAN z zerem - odpowiedz" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SER ŻÓŁTY" + $tab + "10" + $tab + "szt." + $tab + "12.5" + $tab + "23%")
Check "SCAN UPC-A - wpisuje kod z bazy"                           $r.Tekst "0123456789012{ENTER}"

$r = T "1234|SCAN|5901234123457"
Check "SCAN kod zapisany w komorce jako liczba" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "MLEKO" + $tab + "3" + $tab + "l" + $tab + "3.2" + $tab + "8%")

$r = T "1234|SCAN|5900000000024"
Check "SCAN VAT zapisany jako tekst" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "CHLEB" + $tab + "7" + $tab + "szt." + $tab + "4" + $tab + "5%")

$r = T "1234|SCAN|5909999999999"
Check "SCAN nieznany - odpowiedz" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "ADD")
Check "SCAN nieznany - wpisanie"  $r.Tekst "5909999999999{ENTER}"

Check "SCAN niedozwolone znaki (+)"      (T "1234|SCAN|12+3").Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "SCAN niedozwolone znaki ({ENTER})" (T "1234|SCAN|{ENTER}").Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "SCAN pusty kod"                    (T "1234|SCAN|").Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")

# --- 4. tryby i blokady ---
$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
$r = T "1234|SCAN|$code"
Check "tryb USUWANIE" $r.Reply ("OK" + $tab + "FOUND" + $tab + "REMOVE" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")

$global:FakeXl = New-FakeExcel -ActiveSheet "Baza" -Row 10 -Col 3
$r = T "1234|SCAN|$code"
Check "inny arkusz - tryb OTHER" $r.Reply ("OK" + $tab + "FOUND" + $tab + "OTHER" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")

$global:FakeXl = New-FakeExcel -ActiveSheet "Skanowanie" -Row 3 -Col 3
$r = T "1234|SCAN|$code"
Check "kursor w polu Ilosc - BUSY WAITING" $r.Reply ("BUSY" + $tab + "WAITING")
Check "kursor w polu Ilosc - nic nie wpisuje" ($null -eq $r.Tekst) $true

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Hwnd = 999999
$r = T "1234|SCAN|$code"
Check "inne okno na wierzchu - BUSY FOCUS" $r.Reply ("BUSY" + $tab + "FOCUS")
Check "inne okno na wierzchu - nic nie wpisuje" ($null -eq $r.Tekst) $true

foreach ($hr in @(-2147418111, -2146777998, -2147417846)) {
    $global:FakeXl = New-FakeExcel
    $global:FakeXl.State.BusyHr = $hr
    $r = T "1234|SCAN|$code"
    Check ("Excel zajety (HRESULT " + $hr + ") - BUSY EXCEL") $r.Reply ("BUSY" + $tab + "EXCEL")
    Check ("Excel zajety (HRESULT " + $hr + ") - nic nie wpisuje") ($null -eq $r.Tekst) $true
}
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyHr = -2147418111
Check "PING gdy Excel zajety" (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM")

# Excel zajmuje sie dopiero przy czytaniu Bazy (po tym, jak odpowiadal na wczesniejsze pytania)
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyOnBaza = $true
$r = T "1234|SCAN|$code"
Check "Excel zajety przy czytaniu Bazy - BUSY EXCEL" $r.Reply ("BUSY" + $tab + "EXCEL")
Check "Excel zajety przy czytaniu Bazy - nic nie wpisuje" ($null -eq $r.Tekst) $true

# --- 5. ilosc z telefonu ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = $code
$st.Row = 3; $st.Col = 3
$r = T "1234|QTY|2"
Check "QTY dodaje - odpowiedz" $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 2 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 27)")
Check "QTY dodaje - stan w Bazie" ([double]$st.Baza.GetValue(2, 4)) 27.0
Check "QTY - B3 wyczyszczone" ($null -eq $st.Cells["Skanowanie!B3"]) $true

$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
$st = $global:FakeXl.State
$st.Cells["Usuwanie!B3"] = $code
$r = T "1234|QTY|1.5"
Check "QTY ulamek w arkuszu Usuwanie" $r.Reply ("OK" + $tab + "DONE" + $tab + "Usunieto 1.5 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 23.5)")

$global:FakeXl = New-FakeExcel
Check "QTY bez zeskanowanego kodu" (T "1234|QTY|2").Reply ("ERR" + $tab + "Najpierw zeskanuj kod produktu.")
Check "QTY niepoprawna (abc)" (T "1234|QTY|abc").Reply ("ERR" + $tab + "Nieprawidłowa ilość.")
Check "QTY niepoprawna (0)"   (T "1234|QTY|0").Reply ("ERR" + $tab + "Nieprawidłowa ilość.")
Check "QTY niepoprawna (-1)"  (T "1234|QTY|-1").Reply ("ERR" + $tab + "Nieprawidłowa ilość.")

$global:FakeXl = New-FakeExcel -ActiveSheet "Baza"
$global:FakeXl.State.Cells["Baza!B3"] = $code
Check "QTY w arkuszu Baza" (T "1234|QTY|2").Reply ("ERR" + $tab + "W Excelu aktywny jest arkusz 'Baza'. Przejdź do Skanowania lub Usuwania.")

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Cells["Skanowanie!B3"] = $code
$global:FakeXl.State.RefuseQty = $true
Check "QTY odrzucona przez makro" (T "1234|QTY|2").Reply ("ERR" + $tab + "Excel nie przyjął ilości. Sprawdź komunikat na komputerze.")

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Cells["Skanowanie!B3"] = $code
$global:FakeXl.State.BusyHr = -2147418111
Check "QTY gdy Excel zajety" (T "1234|QTY|2").Reply ("BUSY" + $tab + "EXCEL")

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Cells["Skanowanie!B3"] = $code
$global:FakeXl.State.BusyOnSetC3 = $true
Check "QTY - Excel zajety dopiero przy wpisywaniu ilosci" (T "1234|QTY|2").Reply ("BUSY" + $tab + "EXCEL")
Check "QTY zajety - stan w Bazie bez zmian" ([double]$global:FakeXl.State.Baza.GetValue(2, 4)) 25.0

$global:FakeXl = $null
Check "QTY bez Excela" (T "1234|QTY|2").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- 6. anulowanie ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = $code
$st.Row = 3; $st.Col = 3
Check "CANCEL - odpowiedz" (T "1234|CANCEL|").Reply ("OK" + $tab + "CANCELED")
Check "CANCEL - B3 wyczyszczone" ($null -eq $st.Cells["Skanowanie!B3"]) $true
Check "CANCEL - kursor wrocil do B3" ("" + $st.Row + "," + $st.Col) "3,2"

# --- 6b. prawdziwy obiekt COM (ADODB / Scripting.Dictionary): odczyt wlasciwosci musi zglaszac blad ---
function global:Get-Err($sb) {
    try { & $sb; return $null } catch { return $_.Exception }
}
function global:Find-Hr($ex) {
    while ($null -ne $ex) { if ($ex -is [System.Runtime.InteropServices.COMException]) { return $ex.HResult }; $ex = $ex.InnerException }
    return 0
}
$rs = $null; $dic = $null
try { $rs = New-Object -ComObject ADODB.Recordset } catch { Write-Output "INFO  ADODB niedostepny - pomijam testy prawdziwego COM" }
try { $dic = New-Object -ComObject Scripting.Dictionary } catch { Write-Output "INFO  Scripting.Dictionary niedostepny" }
if ($null -ne $rs) {
    $direct = $rs.EOF
    Write-Output ("INFO  PowerShell przy odczycie wlasciwosci COM bez Get-P: " + $(if ($null -eq $direct) { 'po cichu zwraca $null (dlatego odbiornik uzywa Get-P)' } else { 'zglasza wartosc' }))
    $ex = Get-Err { $null = Get-P $rs "EOF" }
    Check "Get-P: blad odczytu wlasciwosci COM jest zglaszany" ($null -ne $ex) $true
    Check "Get-P: wyjatek niesie kod HRESULT z COM (adErrObjectClosed)" (Find-Hr $ex) (-2146824584)
    $ex = Get-Err { Set-P $rs "AbsolutePosition" 1 }
    Check "Set-P: blad zapisu wlasciwosci COM jest zglaszany" ($null -ne $ex) $true
    $ex = Get-Err { $rs.MoveFirst() }
    Check "metoda COM (np. ClearContents/Select) zglasza blad wyjatkiem" ($null -ne $ex) $true
}
if ($null -ne $dic) {
    $dic.Add("a", "wartosc")
    Check "Get-P: odczyt wlasciwosci COM (Count)"          ([int](Get-P $dic "Count")) 1
    Check "Get-P: wlasciwosc COM z parametrem (Item)"      ([string](Get-P $dic "Item" @("a"))) "wartosc"
    $dic2 = New-Object -ComObject Scripting.Dictionary
    Set-P $dic2 "CompareMode" 1
    Check "Set-P: zapis wlasciwosci COM (CompareMode)"     ([int](Get-P $dic2 "CompareMode")) 1
}

# --- 6c. okna tego samego programu (Excel w trybie wielu okien) ---
Add-Type -AssemblyName System.Windows.Forms
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class TestWin32 {
    [DllImport("user32.dll")]
    public static extern IntPtr GetDesktopWindow();
}
"@
$f1 = New-Object System.Windows.Forms.Form
$f2 = New-Object System.Windows.Forms.Form
$h1 = $f1.Handle.ToInt64()
$h2 = $f2.Handle.ToInt64()
$hd = [TestWin32]::GetDesktopWindow().ToInt64()
Check "Test-SameApp: to samo okno"                         (Test-SameApp $h1 $h1) $true
Check "Test-SameApp: dwa okna tego samego procesu"         (Test-SameApp $h1 $h2) $true
Check "Test-SameApp: okno innego procesu (pulpit)"         (Test-SameApp $h1 $hd) $false
Check "Test-SameApp: nieistniejace okno"                   (Test-SameApp $h1 999999) $false
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Hwnd = $h2
$null = [SkanerWin32]::GetForegroundWindow()
$f1.Dispose(); $f2.Dispose()

# --- 7. prawdziwy proces: TCP na porcie 5599 (bez Excela na maszynie testowej) ---
Remove-Item Env:SKANER_NOLOOP -ErrorAction SilentlyContinue
$outFile = Join-Path $env:TEMP "odbiornik-out.txt"
$errFile = Join-Path $env:TEMP "odbiornik-err.txt"
$proc = Start-Process -FilePath "powershell.exe" -ArgumentList @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", (Resolve-Path $recv).Path) -PassThru -WindowStyle Hidden -RedirectStandardOutput $outFile -RedirectStandardError $errFile

function global:Send-Line([string]$line) {
    $c = New-Object System.Net.Sockets.TcpClient
    $c.Connect("127.0.0.1", 5599)
    $c.ReceiveTimeout = 8000
    $s = $c.GetStream()
    $b = (New-Object System.Text.UTF8Encoding($false)).GetBytes($line + "`n")
    $s.Write($b, 0, $b.Length)
    $s.Flush()
    $rd = New-Object System.IO.StreamReader($s, [System.Text.Encoding]::UTF8)
    $resp = $rd.ReadLine()
    $c.Close()
    return $resp
}

$ready = $false
for ($i = 0; $i -lt 40; $i++) {
    try { $x = Send-Line "1234|PING|"; $ready = $true; break } catch { Start-Sleep -Milliseconds 500 }
}
Check "proces odbiornika nasluchuje na porcie" $ready $true
if ($ready) {
    Check "TCP: PING"                     (Send-Line "1234|PING|") ("OK" + $tab + "PING" + $tab + "NOCOM")
    Check "TCP: zly PIN (polskie znaki)"  (Send-Line "0000|PING|") ("ERR" + $tab + "Zły PIN.")
    Check "TCP: niedozwolone znaki"       (Send-Line "1234|SCAN|a+b") ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
    Check "TCP: QTY bez Excela"           (Send-Line "1234|QTY|2") ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
    Check "TCP: SCAN bez Excela"          (Send-Line "1234|SCAN|5900000000017") ("OK" + $tab + "TYPED")
    Start-Sleep -Milliseconds 800
    Check "TCP: proces zyje po wpisaniu klawiszy (PING)" (Send-Line "1234|PING|") ("OK" + $tab + "PING" + $tab + "NOCOM")
}
try { Stop-Process -Id $proc.Id -Force } catch { }
Write-Output "----- wyjscie procesu odbiornika -----"
if (Test-Path $outFile) { Get-Content $outFile | ForEach-Object { Write-Output $_ } }
if (Test-Path $errFile) { Get-Content $errFile | ForEach-Object { Write-Output ("ERR: " + $_) } }

Write-Output ""
Write-Output ("WYNIK: zaliczone " + $global:Pass + ", niezaliczone " + $global:Fail)
if ($global:Fail -gt 0) { exit 1 }
exit 0
