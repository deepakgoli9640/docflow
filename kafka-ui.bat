@echo off
REM Double-click to open Kafka UI (http://localhost:8089): browse topics, the outbox events, consumer groups and lag.
REM Start the project first (start-hpg.bat or start-hpg-lite.bat). Read-only; stop-hpg.bat stops it too.
title HPG - Kafka UI
cd /d "%~dp0"
docker compose -f deploy/docker-compose.yml --profile kafka-ui up -d kafka-ui
if errorlevel 1 (
    echo Could not start Kafka UI. Is Docker Desktop running?
    pause
    exit /b 1
)
echo Kafka UI is starting at http://localhost:8089. The first time, it downloads the image.
timeout /t 15 /nobreak >nul
start "" http://localhost:8089
