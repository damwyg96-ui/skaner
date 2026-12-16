# Wlacza / wylacza automatyczne uruchamianie odbiornika razem z Windows.
# Uzycie:  autostart.ps1 on   |   autostart.ps1 off
# Odbiornik startuje wtedy zminimalizowany (na pasku zadan), po zalogowaniu do Windows.
param(
    [string]$Akcja = "on",
    [string]$Folder = ""      # tylko do testow; zwykle puste (folder Autostart w Windows)
)

$ErrorActionPreference = "Stop"
if ($Folder -eq "") { $Folder = [Environment]::GetFolderPath("Startup") }
$skrot = Join-Path $Folder "Odbiornik skanera do Excela.lnk"
$odbiornik = Join-Path $PSScriptRoot "odbiornik.ps1"

if ($Akcja -eq "on") {
    if (-not (Test-Path $odbiornik)) {
        Write-Host "BLAD: nie widze pliku odbiornik.ps1 obok tego skryptu. Najpierw rozpakuj caly folder z ZIP-a." -ForegroundColor Red
        exit 1
    }
    $ws = New-Object -ComObject WScript.Shell
    $s = $ws.CreateShortcut($skrot)
    $s.TargetPath = Join-Path $env:SystemRoot "System32\WindowsPowerShell\v1.0\powershell.exe"
    $s.Arguments = '-NoProfile -ExecutionPolicy Bypass -File "' + $odbiornik + '"'
    $s.WorkingDirectory = $PSScriptRoot
    $s.WindowStyle = 7
    $s.Description = "Odbiornik skanera do Excela"
    $s.Save()
    Write-Host "Autostart WLACZONY. Odbiornik uruchomi sie sam (zminimalizowany) po zalogowaniu do Windows." -ForegroundColor Green
    Write-Host "Nie przenos folderu z odbiornikiem - skrot wskazuje na obecne miejsce:"
    Write-Host ("   " + $PSScriptRoot)
    exit 0
}

if ($Akcja -eq "off") {
    if (Test-Path $skrot) {
        Remove-Item $skrot -Force
        Write-Host "Autostart WYLACZONY." -ForegroundColor Green
    } else {
        Write-Host "Autostart byl juz wylaczony."
    }
    exit 0
}

Write-Host "Nieznana akcja. Uzyj: on albo off" -ForegroundColor Red
exit 1
