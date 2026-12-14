# ============================================================
#  ODBIORNIK SKANERA DO EXCELA  (wersja 2.1)
#  - wpisuje kody z telefonu (z Enterem) w aktywne okno Excela,
#  - odsyla do telefonu nazwe i stan produktu z arkusza "Baza",
#  - przyjmuje ilosc wpisana na telefonie i wstawia ja w pole Ilosc.
# ============================================================

# ---------- USTAWIENIA (mozesz zmienic) ----------
$Port          = 5599     # ten sam port wpisz w aplikacji
$Haslo         = "1234"   # PIN - ten sam wpisz w aplikacji (same cyfry)
$DodajEnter    = $true    # po kodzie naciskaj Enter (potrzebne dla makr w Excelu)
$MaxWierszBazy = 3000     # ile wierszy arkusza Baza przeszukiwac
# --------------------------------------------------

try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
try { $Host.UI.RawUI.WindowTitle = "Odbiornik skanera do Excela" } catch { }
Add-Type -AssemblyName System.Windows.Forms

Add-Type @"
using System;
using System.Runtime.InteropServices;
public class SkanerWin32 {
    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
    public static uint PidOf(IntPtr h) { uint p; GetWindowThreadProcessId(h, out p); return p; }
}
"@

$Inv = [System.Globalization.CultureInfo]::InvariantCulture

# ---------- pomocnicze ----------

function Test-ComBusy($ex) {
    # Excel odrzuca wywolania, gdy edytujesz komorke albo jest otwarte okno dialogowe.
    while ($null -ne $ex) {
        $h = $ex.HResult
        if ($h -eq -2147418111 -or $h -eq -2146777998 -or $h -eq -2147417846) { return $true }
        $ex = $ex.InnerException
    }
    return $false
}

# WAZNE (Windows PowerShell 5.1): wyjatek z ODCZYTU wlasciwosci obiektu COM jest po cichu pomijany -
# PowerShell zwraca $null zamiast bledu. Przez to zajety Excel (okno dialogowe, edycja komorki)
# wygladal jak "brak Excela", a kod trafial prosto w okno dialogowe. Dlatego wlasciwosci Excela
# czytamy i zapisujemy przez InvokeMember - on zawsze zglasza blad (z kodem HRESULT w wyjatku).
function Get-P($o, [string]$name, $a = $null) {
    $r = $o.GetType().InvokeMember($name, [System.Reflection.BindingFlags]"GetProperty,InvokeMethod", $null, $o, $a)
    return ,$r
}

function Set-P($o, [string]$name, $v) {
    [void]$o.GetType().InvokeMember($name, [System.Reflection.BindingFlags]::SetProperty, $null, $o, @($v))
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

# Opis sytuacji w Excelu dla kodu $kod.
# Status: NOCOM (nie widze Excela/bazy), COM (polaczono, bez szukania), FOUND, NOTFOUND,
#         WAITING (kursor czeka w polu Ilosc), BUSY (Excel zajety), FOCUS (aktywne inne okno)
function Get-Context([string]$kod) {
    $c = @{ Status = "NOCOM"; Mode = "OTHER"; Code = ""; Name = ""; Stock = ""; Unit = ""; Price = ""; Vat = "" }
    $xl = Get-Excel
    if ($null -eq $xl) { return $c }
    try {
        $wb = $null
        try { $wb = Get-P $xl "ActiveWorkbook"; $null = Get-P (Get-P $wb "Worksheets") "Item" @("Baza") } catch { if (Test-ComBusy $_.Exception) { throw }; $wb = $null }
        if ($null -eq $wb) {
            $wbs = Get-P $xl "Workbooks"
            $ile = [int](Get-P $wbs "Count")
            for ($i = 1; $i -le $ile; $i++) {
                try { $w = Get-P $wbs "Item" @($i); $null = Get-P (Get-P $w "Worksheets") "Item" @("Baza"); $wb = $w; break } catch { if (Test-ComBusy $_.Exception) { throw } }
            }
        }
        if ($null -eq $wb) { return $c }
        $c.Status = "COM"

        # czy Excel jest aktywnym oknem (zeby nie wpisac kodu np. do przegladarki)
        $fg = [SkanerWin32]::GetForegroundWindow().ToInt64()
        $excelFocused = Test-SameApp $fg ([int64](Get-P $xl "Hwnd"))

        $aktywny = $false
        try { $aktywny = ([string](Get-P (Get-P $xl "ActiveWorkbook") "Name") -eq [string](Get-P $wb "Name")) } catch { if (Test-ComBusy $_.Exception) { throw } }
        if ($aktywny) {
            $arkusz = [string](Get-P (Get-P $xl "ActiveSheet") "Name")
            if ($arkusz -eq "Skanowanie" -or $arkusz -eq "Usuwanie") {
                $komorka = Get-P $xl "ActiveCell"
                $row = [int](Get-P $komorka "Row")
                $col = [int](Get-P $komorka "Column")
                if ($row -eq 3 -and $col -eq 3) {
                    $c.Status = "WAITING"
                    return $c
                }
                if ($row -eq 3 -and $col -eq 2) {
                    if ($arkusz -eq "Skanowanie") { $c.Mode = "ADD" } else { $c.Mode = "REMOVE" }
                }
            }
        }

        if ([string]::IsNullOrEmpty($kod)) { return $c }

        if (-not $excelFocused) {
            $c.Status = "FOCUS"
            return $c
        }

        # szukanie kodu w arkuszu Baza (kolumna C); dopasowuje tez 12/13-cyfrowe warianty EAN/UPC
        $kandydaci = @($kod)
        if ($kod -match '^[0-9]{12}$') { $kandydaci += ("0" + $kod) }
        if ($kod -match '^0[0-9]{12}$') { $kandydaci += $kod.Substring(1) }

        $baza = Get-P (Get-P $wb "Worksheets") "Item" @("Baza")
        $zakres = Get-P $baza "Range" @(("A1:H" + $MaxWierszBazy))
        $v = Get-P $zakres "Value2"
        $znaleziony = 0
        for ($r = 2; $r -le $MaxWierszBazy; $r++) {
            $k = $v[$r, 3]
            if ($null -eq $k) { continue }
            if ($k -is [double]) { $ks = $k.ToString("0", $Inv) } else { $ks = ([string]$k).Trim() }
            if ($ks -eq "") { continue }
            if ($kandydaci -ccontains $ks) { $znaleziony = $r; break }
        }

        if ($znaleziony -eq 0) {
            $c.Status = "NOTFOUND"
            return $c
        }

        $r = $znaleziony
        $ks = $v[$r, 3]
        if ($ks -is [double]) { $ks = $ks.ToString("0", $Inv) }
        $c.Code  = ([string]$ks).Trim()
        $c.Name  = Clean-Text $v[$r, 2]
        $stan = Format-Num $v[$r, 4]
        if ($stan -eq "") { $stan = "0" }
        $c.Stock = $stan
        $c.Unit  = Clean-Text $v[$r, 5]
        $c.Price = Format-Num $v[$r, 7]
        $vat = $v[$r, 6]
        if ($vat -is [double]) { $c.Vat = ([math]::Round($vat * 100, 2)).ToString("0.##", $Inv) + "%" } else { $c.Vat = Clean-Text $vat }
        $c.Status = "FOUND"
        return $c
    } catch {
        if (Test-ComBusy $_.Exception) { $c.Status = "BUSY" } else { $c.Status = "NOCOM" }
        return $c
    }
}

# Wstawia ilosc w pole C3 aktywnego arkusza Skanowanie/Usuwanie (uruchamia makro Excela).
function Set-Quantity([double]$q) {
    $xl = Get-Excel
    if ($null -eq $xl) { return @{ Ok = $false; Busy = $false; Text = "Odbiornik nie widzi otwartego Excela." } }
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
        $po = [string](Get-P (Get-P $ws "Range" @("B3")) "Value2")
        if ($po.Trim() -ne "") {
            return @{ Ok = $false; Busy = $false; Text = "Excel nie przyjął ilości. Sprawdź komunikat na komputerze." }
        }
        $txt = Clean-Text (Get-P (Get-P $ws "Range" @("B18")) "Value2")
        return @{ Ok = $true; Busy = $false; Text = $txt }
    } catch {
        if (Test-ComBusy $_.Exception) { return @{ Ok = $false; Busy = $true; Text = "" } }
        return @{ Ok = $false; Busy = $false; Text = ("Błąd Excela: " + $_.Exception.Message) }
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
            $null = $b3.ClearContents()
            $null = $c3.ClearContents()
            $null = $b3.Select()
        }
    } catch { }
}

function Stamp { return (Get-Date -Format "HH:mm:ss") }

# Obsluga jednej wiadomosci z telefonu. Zwraca @{ Reply = tekst odpowiedzi; Tekst = co wpisac klawiatura albo $null }.
function Handle-Line([string]$line) {
    $out = @{ Reply = "ERR`tBłąd odbiornika."; Tekst = $null }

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
    $payload = ""
    if ($parts.Count -ge 3) { $payload = $parts[2].Trim() }

    if ($pin -cne $Haslo) {
        $out.Reply = "ERR`tZły PIN."
        Write-Host ((Stamp) + "  odrzucono: zly PIN") -ForegroundColor Yellow
        return $out
    }

    if ($cmd -ceq "PING") {
        $ctx = Get-Context ""
        if ($ctx.Status -eq "NOCOM") { $out.Reply = "OK`tPING`tNOCOM" } else { $out.Reply = "OK`tPING`tCOM" }
        Write-Host ((Stamp) + "  test polaczenia z telefonu: " + $ctx.Status) -ForegroundColor Green
        return $out
    }

    if ($cmd -ceq "SCAN") {
        if ($payload -notmatch '^[0-9A-Za-z .\-_/]{1,64}$') {
            $out.Reply = "ERR`tKod zawiera niedozwolone znaki."
            Write-Host ((Stamp) + "  odrzucono kod z niedozwolonymi znakami") -ForegroundColor Yellow
            return $out
        }
        $ctx = Get-Context $payload
        $tekst = $null
        switch ($ctx.Status) {
            "BUSY"     { $out.Reply = "BUSY`tEXCEL";   Write-Host ((Stamp) + "  Excel zajety - nie wpisano: " + $payload) -ForegroundColor Yellow }
            "WAITING"  { $out.Reply = "BUSY`tWAITING"; Write-Host ((Stamp) + "  kursor czeka w polu Ilosc - nie wpisano: " + $payload) -ForegroundColor Yellow }
            "FOCUS"    { $out.Reply = "BUSY`tFOCUS";   Write-Host ((Stamp) + "  aktywne inne okno niz Excel - nie wpisano: " + $payload) -ForegroundColor Yellow }
            "FOUND"    {
                $out.Reply = "OK`tFOUND`t" + $ctx.Mode + "`t" + $ctx.Name + "`t" + $ctx.Stock + "`t" + $ctx.Unit + "`t" + $ctx.Price + "`t" + $ctx.Vat
                $tekst = $ctx.Code
                Write-Host ((Stamp) + "  znaleziono: " + $ctx.Name + "  (stan " + $ctx.Stock + " " + $ctx.Unit + ")")
            }
            "NOTFOUND" {
                $out.Reply = "OK`tNOTFOUND`t" + $ctx.Mode
                $tekst = $payload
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

    $out.Reply = "ERR`tNieznane polecenie."
    return $out
}

# Testy automatyczne wczytuja tylko funkcje (bez uruchamiania nasluchu).
if ($env:SKANER_NOLOOP -eq "1") { return }

# ---------- start ----------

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

Write-Host ""
Write-Host "=== ODBIORNIK SKANERA DO EXCELA (v2.1) - DZIALA ===" -ForegroundColor Green
Write-Host ""
Write-Host "W aplikacji na telefonie wpisz jeden z adresow (ten z Twojej sieci Wi-Fi):"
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
Write-Host "NIE klikaj w to czarne okno (zatrzymuje odbieranie). Jesli sie zatnie - nacisnij w nim Enter."
Write-Host "Aby zakonczyc: zamknij to okno."
Write-Host ""

# ---------- petla glowna ----------

while ($true) {
    if (-not $listener.Pending()) {
        Start-Sleep -Milliseconds 40
        continue
    }

    $client = $listener.AcceptTcpClient()
    $stream = $null
    $res    = @{ Reply = "ERR`tBłąd odbiornika."; Tekst = $null }

    try {
        $client.ReceiveTimeout = 2000
        $client.SendTimeout    = 2000
        $stream = $client.GetStream()
        $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
        $line   = $reader.ReadLine()
        $res    = Handle-Line $line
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

    if ($null -ne $res.Tekst) {
        try {
            [System.Windows.Forms.SendKeys]::SendWait($res.Tekst)
        } catch {
            Write-Host ("Nie udalo sie wpisac kodu: " + $_.Exception.Message) -ForegroundColor Red
        }
    }
}
