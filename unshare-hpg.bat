@echo off
REM Double-click to stop sharing the project on the internet (the project keeps running locally).
title HPG - stop sharing
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\windows\share.ps1" -Stop
echo.
pause
