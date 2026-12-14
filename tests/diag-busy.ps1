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
