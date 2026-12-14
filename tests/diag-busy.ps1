# Diagnostyka: jak Windows PowerShell 5.1 zachowuje sie, gdy getter obiektu COM/.NET rzuca wyjatek.
$env:SKANER_NOLOOP = "1"
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class BusyExcel {
    private int h;
    public BusyExcel(int hresult) { h = hresult; }
    public int Hwnd { get { return 0; } }
    public object ActiveWorkbook { get { throw new COMException("Call was rejected by callee", h); } }
    public object ActiveSheet { get { throw new COMException("Call was rejected by callee", h); } }
}
"@
function Describe($e) {
    $s = ""; $x = $e
    while ($null -ne $x) { $s += "[" + $x.GetType().FullName + " hr=" + $x.HResult + "] "; $x = $x.InnerException }
    return $s
}
function F-Direct($b) {
    try { $v = $b.ActiveSheet; return "brak wyjatku; v null=" + ($null -eq $v) } catch { return "zlapano: " + (Describe $_.Exception) }
}
function F-Nested($b) {
    try {
        try { $v = $b.ActiveSheet; return "brak wyjatku; v null=" + ($null -eq $v) } catch { throw }
    } catch { return "zlapano zewnetrznie: " + (Describe $_.Exception) }
}
foreach ($pref in @("Continue", "Stop")) {
    $ErrorActionPreference = $pref
    Write-Output ("=== ErrorActionPreference = " + $pref)
    $b = New-Object BusyExcel -ArgumentList -2147418111
    $Error.Clear()
    Write-Output ("F-Direct : " + (F-Direct $b))
    Write-Output ("F-Nested : " + (F-Nested $b))
    Write-Output ("liczba bledow w `$Error: " + $Error.Count)
    if ($Error.Count -gt 0) { Write-Output ("pierwszy w `$Error: " + (Describe $Error[0].Exception)) }
}
Write-Output ("PS version: " + $PSVersionTable.PSVersion)

# --- inne warianty zachowania getterow ---
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class BoomObj {
    public int Plain { get { throw new InvalidOperationException("boom plain"); } }
    public int ViaCom { get { throw new COMException("com boom", -2147418111); } }
    public int Meth() { throw new COMException("com method boom", -2147418111); }
}
"@
$ErrorActionPreference = "Continue"
$o = New-Object BoomObj
try { $v = $o.Plain; Write-Output ("Plain getter: brak wyjatku, v=[" + $v + "]") } catch { Write-Output ("Plain getter: zlapano " + $_.Exception.GetType().FullName) }
try { $v = $o.ViaCom; Write-Output ("COM getter (.NET): brak wyjatku, v=[" + $v + "]") } catch { Write-Output ("COM getter (.NET): zlapano " + $_.Exception.GetType().FullName) }
try { $v = $o.Meth(); Write-Output ("metoda: brak wyjatku") } catch { Write-Output ("metoda: zlapano " + $_.Exception.GetType().FullName + " inner=" + $_.Exception.InnerException.GetType().FullName + " hr=" + $_.Exception.InnerException.HResult) }

# --- prawdziwy obiekt COM, ktorego getter rzuca wyjatek (ADODB: zamkniety Recordset) ---
foreach ($pref in @("Continue", "Stop")) {
    $ErrorActionPreference = $pref
    try {
        $rs = New-Object -ComObject ADODB.Recordset
        try { $v = $rs.EOF; Write-Output ("ADODB pref=" + $pref + ": brak wyjatku, EOF=[" + $v + "] bledow w Error=" + $Error.Count) } catch { Write-Output ("ADODB pref=" + $pref + ": zlapano " + (Describe $_.Exception)) }
        try { $v = $rs.GetType().InvokeMember("EOF", [System.Reflection.BindingFlags]::GetProperty, $null, $rs, $null); Write-Output ("ADODB InvokeMember pref=" + $pref + ": brak wyjatku, v=[" + $v + "]") } catch { Write-Output ("ADODB InvokeMember pref=" + $pref + ": zlapano " + (Describe $_.Exception)) }
    } catch { Write-Output ("ADODB niedostepny: " + $_.Exception.Message) }
}
$ErrorActionPreference = "Continue"
# InvokeMember na atrapie .NET
$b = New-Object BusyExcel -ArgumentList -2147418111
try { $v = $b.GetType().InvokeMember("ActiveSheet", [System.Reflection.BindingFlags]::GetProperty, $null, $b, $null); Write-Output "InvokeMember na atrapie: brak wyjatku" } catch { Write-Output ("InvokeMember na atrapie: zlapano " + (Describe $_.Exception)) }

# test na prawdziwym odbiorniku
. (Join-Path $PSScriptRoot "..\odbiornik\odbiornik.ps1")
function global:Get-Excel { return $global:FakeXl }
foreach ($pref in @("Continue", "Stop")) {
    $ErrorActionPreference = $pref
    $global:FakeXl = New-Object BusyExcel -ArgumentList -2147418111
    $c = Get-Context "5900000000017"
    Write-Output ("Get-Context pref=" + $pref + " -> Status=" + $c.Status)
    $q = Set-Quantity 2
    Write-Output ("Set-Quantity pref=" + $pref + " -> Busy=" + $q.Busy + " Ok=" + $q.Ok + " Text=" + $q.Text)
}
