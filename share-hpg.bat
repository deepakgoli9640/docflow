@echo off
REM Double-click to share the running project on the internet (free Cloudflare tunnel, no account needed).
REM Start the project first with start-hpg.bat.
title HPG - sharing
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\windows\share.ps1"
echo.
pause
