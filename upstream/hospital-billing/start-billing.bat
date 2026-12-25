@echo off
rem Starts City Hospital Billing (needs Docker Desktop and a running HPG).
cd /d "%~dp0"
docker network inspect hpg_default >nul 2>&1
if errorlevel 1 (
  echo HPG is not running. Start it first with start-hpg-lite.bat or start-hpg.bat in the repository folder.
  pause
  exit /b 1
)
echo Building and starting City Hospital Billing (the first build takes a few minutes)...
docker compose up -d --build
if errorlevel 1 (
  echo Could not start City Hospital Billing.
  pause
  exit /b 1
)
echo.
echo City Hospital Billing: http://localhost:8095   (user desk, password desk)
echo Next: Settings - paste the hospital's API key id, secret and webhook secret from HPG registration.
start "" http://localhost:8095
pause
