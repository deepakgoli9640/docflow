@echo off
REM Double-click to open the developer tools: Kafka UI (http://localhost:8089) in the browser and HPG's
REM databases in DBeaver. Start the project first (start-hpg.bat or start-hpg-lite.bat).
REM   open-tools.bat              all six databases
REM   open-tools.bat payment_db   only that database
title HPG - tools
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\windows\open-tools.ps1" %*
echo.
pause
