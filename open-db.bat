@echo off
REM Double-click to open HPG's databases: a menu of the six databases (psql) and pgAdmin.
REM   open-db.bat payment_db   opens one database directly;   open-db.bat pgadmin   starts pgAdmin.
REM Works with start-hpg.bat and with the VS Code dev container (keep it open). Guide: docs\dev-containers.md
title HPG - databases
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\windows\open-db.ps1" %*
echo.
pause
