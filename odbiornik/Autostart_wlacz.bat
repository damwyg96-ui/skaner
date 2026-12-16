@echo off
title Autostart odbiornika - wlaczanie
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0autostart.ps1" on
echo.
pause
