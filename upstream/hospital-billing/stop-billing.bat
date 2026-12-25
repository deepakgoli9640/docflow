@echo off
rem Stops City Hospital Billing. Its data is kept (add -v to the command below to delete it).
cd /d "%~dp0"
docker compose down
pause
