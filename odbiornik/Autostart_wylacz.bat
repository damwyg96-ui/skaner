@echo off
title Autostart odbiornika - wylaczanie
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0autostart.ps1" off
echo.
pause
