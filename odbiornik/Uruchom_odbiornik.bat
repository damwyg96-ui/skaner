@echo off
title Odbiornik skanera do Excela
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0odbiornik.ps1"
echo.
echo Odbiornik zostal zamkniety.
pause
