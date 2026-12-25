@echo off
REM Double-click to open HPG's databases in DBeaver (needs DBeaver installed and the project running).
REM   open-dbeaver.bat              menu
REM   open-dbeaver.bat payment_db   one database
REM   open-dbeaver.bat all          all six
title HPG - DBeaver
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\windows\open-dbeaver.ps1" %*
echo.
pause
