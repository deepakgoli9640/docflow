# Opens the developer tools in one go. Launched by open-tools.bat.
#   1. Kafka UI  (http://localhost:8089): topics, events, consumer groups and lag   - same as kafka-ui.bat
#   2. DBeaver   with HPG's databases, connected, SQL editor open                   - same as open-dbeaver.bat
#
#   open-tools.bat                all six databases
#   open-tools.bat payment_db     only that database in DBeaver
#
# Needs the project running (start-hpg.bat or start-hpg-lite.bat) and DBeaver installed. If one of the two
# cannot open, the other still does.
param([string]$Database = 'all')

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $root
$kafkaUi = 'http://localhost:8089'
function Step($text) { Write-Host ""; Write-Host "==> $text" -ForegroundColor Cyan }
$problems = @()

# ---------------------------------------------------------------- 1. Start Kafka UI (it boots while DBeaver opens)
Step 'Starting Kafka UI'
& docker compose -f deploy/docker-compose.yml --profile kafka-ui up -d kafka-ui
$kafkaStarted = ($LASTEXITCODE -eq 0)
if (-not $kafkaStarted) { $problems += 'Kafka UI did not start. Is Docker Desktop running?' }

# ---------------------------------------------------------------- 2. DBeaver
Step 'Opening the databases in DBeaver'
$global:LASTEXITCODE = 0   # open-dbeaver.ps1 sets it only when it fails
& (Join-Path $PSScriptRoot 'open-dbeaver.ps1') $Database
if ($LASTEXITCODE -ne 0) { $problems += 'DBeaver did not open (see the message above).' }

# ---------------------------------------------------------------- 3. Kafka UI in the browser, once it answers
if ($kafkaStarted) {
    Step "Waiting for Kafka UI at $kafkaUi"
    $up = $false
    for ($i = 0; $i -lt 60 -and -not $up; $i++) {
        try { Invoke-WebRequest $kafkaUi -UseBasicParsing -TimeoutSec 3 | Out-Null; $up = $true } catch { Start-Sleep -Seconds 2 }
    }
    if ($up) { Write-Host 'Kafka UI is up.'; Start-Process $kafkaUi }
    else { $problems += "Kafka UI did not answer yet. Open $kafkaUi in a minute, or: docker compose -f deploy/docker-compose.yml logs kafka-ui" }
}

Write-Host ''
if ($problems.Count -eq 0) {
    Write-Host 'Done: Kafka UI at http://localhost:8089 and the databases in DBeaver.' -ForegroundColor Green
} else {
    foreach ($p in $problems) { Write-Host $p -ForegroundColor Yellow }
    exit 1
}
