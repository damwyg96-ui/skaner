@echo off
title Odbiornik skanera do Excela (uruchamianie)
start "Odbiornik skanera" /min powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0odbiornik.ps1"
