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

# --- atrapa Excela ---
function global:New-FakeRange($st, $sheetName, $addr) {
    $r = New-Object PSObject
    $r | Add-Member NoteProperty State $st
    $r | Add-Member NoteProperty SheetName $sheetName
    $r | Add-Member NoteProperty Addr $addr
    $r | Add-Member -MemberType ScriptProperty -Name Value2 -Value {
        if ($this.Addr -like "A1:H*") { return ,$this.State.Baza }
        return $this.State.Cells[$this.SheetName + "!" + $this.Addr]
    } -SecondValue {
        $v = $args[0]
        $this.State.Cells[$this.SheetName + "!" + $this.Addr] = $v
        if ($this.Addr -eq "C3") { Invoke-FakeMacro $this.State $this.SheetName $v }
    }
    $r | Add-Member -MemberType ScriptMethod -Name ClearContents -Value {
        $this.State.Cells[$this.SheetName + "!" + $this.Addr] = $null
        return $true
    }
    $r | Add-Member -MemberType ScriptMethod -Name Select -Value {
        if ($this.Addr -eq "B3") { $this.State.Row = 3; $this.State.Col = 2 }
        return $true
    }
    return $r
}

function global:New-FakeSheet($st, $name) {
    $s = New-Object PSObject
    $s | Add-Member NoteProperty State $st
    $s | Add-Member NoteProperty Name $name
    $s | Add-Member -MemberType ScriptMethod -Name Range -Value {
        param($addr)
        return (New-FakeRange $this.State $this.Name $addr)
    }
    return $s
}

# udaje makro Excela: dopisuje/odejmuje ilosc dla kodu z B3, czyszczi B3/C3, wpisuje B18
function global:Invoke-FakeMacro($st, $sheetName, $qty) {
    if ($st.RefuseQty) { return }
    $code = [string]$st.Cells[$sheetName + "!B3"]
    $baza = $st.Baza
    $found = 0
    for ($r = 2; $r -le 3000; $r++) {
        $k = $baza.GetValue($r, 3)
        if ($null -eq $k) { continue }
        if ($k -is [double]) { $ks = $k.ToString("0") } else { $ks = [string]$k }
        if ($ks -eq $code) { $found = $r; break }
    }
    if ($found -eq 0) { return }
    $stan = [double]$baza.GetValue($found, 4)
    if ($sheetName -eq "Usuwanie") { $nowy = $stan - $qty; $verb = "Usunieto" } else { $nowy = $stan + $qty; $verb = "Dodano" }
    $baza.SetValue([double]$nowy, $found, 4)
    $st.Cells[$sheetName + "!B18"] = $verb + " " + $qty + " szt. do: " + $baza.GetValue($found, 2) + " (bylo " + $stan + ", jest " + $nowy + ")"
    $st.Cells[$sheetName + "!B3"] = $null
    $st.Cells[$sheetName + "!C3"] = $null
    $st.Row = 3
    $st.Col = 2
}

function global:Throw-Busy($st) {
    if ($st.Busy) { throw (New-Object System.Runtime.InteropServices.COMException("Call was rejected by callee", -2147418111)) }
}

function global:New-FakeExcel {
    param([string]$ActiveSheet = "Skanowanie", [int]$Row = 3, [int]$Col = 2)
    $st = @{
        ActiveSheet = $ActiveSheet; Row = $Row; Col = $Col
        Hwnd = [int64][SkanerWin32]::GetForegroundWindow().ToInt64()
        Busy = $false; RefuseQty = $false
        Cells = @{}
        Baza = $null
        Wb = $null
    }
    # tablica 2D indeksowana od 1 - tak jak zwraca Excel (Range.Value2)
    $baza = [Array]::CreateInstance([object], [int[]]@(3000, 8), [int[]]@(1, 1))
    $rows = @(
        @(2, "SOKOŁÓW PARÓWKI", "5900000000017", 25.0, "szt.", 0.05, 4.5),
        @(3, "BANANY", $null, 1.5, "kg", 0.05, 5.99),
        @(4, "SER ŻÓŁTY", "0123456789012", 10.0, "szt.", 0.23, 12.5),
        @(5, "MLEKO", 5901234123457.0, 3.0, "l", 0.08, 3.2),
        @(6, "CHLEB", "5900000000024", 7.0, "szt.", "5%", 4.0)
    )
    foreach ($rw in $rows) {
        for ($c = 1; $c -le 6; $c++) { $baza.SetValue($rw[$c], [int]$rw[0], $c + 1) }
    }
    $st.Baza = $baza

    $coll = New-Object PSObject
    $coll | Add-Member NoteProperty State $st
    $coll | Add-Member -MemberType ScriptMethod -Name Item -Value {
        param($n)
        if (@("Baza", "Skanowanie", "Usuwanie", "Historia") -contains $n) { return (New-FakeSheet $this.State $n) }
        throw (New-Object System.Runtime.InteropServices.COMException("Subscript out of range", -2146827864))
    }
    $wb = New-Object PSObject
    $wb | Add-Member NoteProperty Name "magazyn.xlsm"
    $wb | Add-Member NoteProperty Worksheets $coll
    $st.Wb = $wb

    $xl = New-Object PSObject
    $xl | Add-Member NoteProperty State $st
    $xl | Add-Member -MemberType ScriptProperty -Name Hwnd -Value { $this.State.Hwnd }
    $xl | Add-Member -MemberType ScriptProperty -Name ActiveWorkbook -Value { Throw-Busy $this.State; return $this.State.Wb }
    $xl | Add-Member -MemberType ScriptProperty -Name Workbooks -Value { return ,@($this.State.Wb) }
    $xl | Add-Member -MemberType ScriptProperty -Name ActiveSheet -Value { Throw-Busy $this.State; return (New-FakeSheet $this.State $this.State.ActiveSheet) }
    $xl | Add-Member -MemberType ScriptProperty -Name ActiveCell -Value {
        Throw-Busy $this.State
        $c = New-Object PSObject
        $c | Add-Member NoteProperty Row $this.State.Row
        $c | Add-Member NoteProperty Column $this.State.Col
        return $c
    }
    return $xl
}

Add-Type @"
using System;
using System.Runtime.InteropServices;
public class BusyExcel {
    private int h;
    public BusyExcel(int hresult) { h = hresult; }
    public int Hwnd { get { return 0; } }
    public object ActiveWorkbook { get { throw new COMException("Call was rejected by callee", h); } }
    public object ActiveSheet { get { throw new COMException("Call was rejected by callee", h); } }
    public object ActiveCell { get { throw new COMException("Call was rejected by callee", h); } }
    public object Workbooks { get { throw new COMException("Call was rejected by callee", h); } }
}
"@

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
    $global:FakeXl = New-Object BusyExcel -ArgumentList $hr
    $r = T "1234|SCAN|$code"
    Check ("Excel zajety (HRESULT " + $hr + ") - BUSY EXCEL") $r.Reply ("BUSY" + $tab + "EXCEL")
    Check ("Excel zajety (HRESULT " + $hr + ") - nic nie wpisuje") ($null -eq $r.Tekst) $true
}
$global:FakeXl = New-Object BusyExcel -ArgumentList -2147418111
Check "PING gdy Excel zajety" (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM")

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

$global:FakeXl = New-Object BusyExcel -ArgumentList -2147418111
Check "QTY gdy Excel zajety" (T "1234|QTY|2").Reply ("BUSY" + $tab + "EXCEL")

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
