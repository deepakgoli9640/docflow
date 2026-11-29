# Opens HPG's Postgres databases from Windows. Launched by open-db.bat.
#
#   open-db.bat                 menu: pick a database (opens psql) or pgAdmin
#   open-db.bat payment_db      straight into psql on payment_db
#   open-db.bat pgadmin         start pgAdmin with the password on the clipboard
#
# Works with the stack from start-hpg.bat and with the VS Code dev container (which forwards port 5432 to this
# computer while the folder is open in the container). Needs PostgreSQL or pgAdmin installed for psql/pgAdmin;
# without them it falls back to psql inside the Postgres container (start-hpg.bat stack only).
param([string]$Target = '')

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $root

$databases = @('merchant_db', 'payment_db', 'refund_db', 'transaction_db', 'notification_db', 'recon_db')

function Say([string]$text, [string]$color = 'Gray') { Write-Host $text -ForegroundColor $color }

# --- Password (superuser "postgres", from deploy\env\.env) ----------------------------------------------------
$password = $null
$envFile = Join-Path $root 'deploy\env\.env'
if (Test-Path $envFile) {
    $line = Get-Content $envFile | Where-Object { $_ -match '^POSTGRES_PASSWORD=' } | Select-Object -First 1
    if ($line) { $password = $line.Substring('POSTGRES_PASSWORD='.Length).Trim() }
}
if (-not $password) {
    Say 'deploy\env\.env not found here (for example the dev container was cloned into a container volume).' Yellow
    Say 'In the dev container terminal run:  grep ^POSTGRES_PASSWORD= deploy/env/.env' Yellow
    $password = (Read-Host 'Paste the POSTGRES_PASSWORD value').Trim()
    if (-not $password) { Say 'No password given.' Red; exit 1 }
}

# --- Tools ----------------------------------------------------------------------------------------------------
function Find-First([string[]]$patterns) {
    foreach ($p in $patterns) {
        $hit = Get-ChildItem -Path $p -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    return $null
}

$psql = $null
$cmd = Get-Command psql.exe -ErrorAction SilentlyContinue
if ($cmd) { $psql = $cmd.Source }
if (-not $psql) {
    $psql = Find-First @(
        "$env:ProgramFiles\PostgreSQL\*\bin\psql.exe",
        "$env:ProgramFiles\pgAdmin 4\runtime\psql.exe",
        "$env:ProgramFiles\pgAdmin 4\v*\runtime\psql.exe",
        "$env:LOCALAPPDATA\Programs\pgAdmin 4\runtime\psql.exe")
}
$pgAdmin = Find-First @(
    "$env:ProgramFiles\pgAdmin 4\runtime\pgAdmin4.exe",
    "$env:ProgramFiles\pgAdmin 4\v*\runtime\pgAdmin4.exe",
    "$env:ProgramFiles\PostgreSQL\*\pgAdmin 4\runtime\pgAdmin4.exe",
    "$env:LOCALAPPDATA\Programs\pgAdmin 4\runtime\pgAdmin4.exe")

$env:PGPASSWORD = $password
$env:PGCONNECT_TIMEOUT = '3'

# --- Where is HPG's Postgres? ---------------------------------------------------------------------------------
# A PostgreSQL installed on Windows may already own 5432; VS Code then forwards the dev container's 5432 to the
# next free port. HPG's server is the one where merchant_db opens with HPG's password.
function Test-Port([int]$port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $async = $client.BeginConnect('127.0.0.1', $port, $null, $null)
        return ($async.AsyncWaitHandle.WaitOne(500) -and $client.Connected)
    } catch { return $false } finally { $client.Close() }
}

function Test-Hpg([int]$port) {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try {
        $out = & $psql -h localhost -p $port -U postgres -d merchant_db -w -tAc 'select 1' 2>$null
        return ($LASTEXITCODE -eq 0 -and "$out".Trim() -eq '1')
    } finally { $ErrorActionPreference = $old }
}

$port = $null
$mode = $null
$open = @(5432..5439 | Where-Object { Test-Port $_ })
if ($psql) {
    foreach ($p in $open) { if (Test-Hpg $p) { $port = $p; $mode = 'local'; break } }
} elseif ($open.Count -gt 0) {
    $port = $open[0]   # cannot check without psql; pgAdmin will tell
}

if (-not $mode -and (Get-Command docker -ErrorAction SilentlyContinue)) {
    # Fallback: psql inside the Postgres container (stack started with start-hpg.bat on Docker Desktop).
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    $id = & docker compose -f deploy/docker-compose.yml ps -q postgres 2>$null
    $ErrorActionPreference = $old
    if ($LASTEXITCODE -eq 0 -and $id) { $mode = 'docker'; if (-not $port) { $port = 5432 } }
}

if (-not $mode -and -not ($port -and $pgAdmin)) {
    Say 'HPG''s database is not reachable from Windows.' Red
    Say ''
    Say '  * Stack from start-hpg.bat: start it first (start-hpg.bat), then run open-db.bat again.'
    Say '  * VS Code dev container: keep the folder open in the container and check the Ports tab lists 5432'
    Say '    (otherwise: Forward a Port -> 5432). Then run open-db.bat again.'
    if ($open.Count -gt 0 -and $psql) {
        Say ''
        Say "  Port(s) $($open -join ', ') answer, but HPG's merchant_db did not open there with HPG's password:" Yellow
        Say '  that is probably a PostgreSQL installed on Windows, or deploy\env\.env does not match the database.' Yellow
    }
    exit 1
}

# --- Actions --------------------------------------------------------------------------------------------------
function Open-Psql([string]$db) {
    Say ''
    Say "==> psql on $db   (\dt lists tables, \d <table> shows columns, \q goes back)" Cyan
    Say "    Try: SELECT id, event_type, topic, published_at FROM outbox_events ORDER BY id DESC LIMIT 10;" DarkGray
    if (-not $mode) {
        Say 'psql is not installed. Install PostgreSQL (it includes psql) or use the pgAdmin option.' Red
        return
    }
    if ($mode -eq 'local') {
        & $psql -h localhost -p $port -U postgres -d $db
    } else {
        & docker compose -f deploy/docker-compose.yml exec postgres psql -U postgres -d $db
    }
}

function Open-PgAdmin {
    if (-not $pgAdmin) {
        Say 'pgAdmin is not installed. Get it from https://www.pgadmin.org/download/ or use a psql option.' Red
        return
    }
    Set-Clipboard -Value $password
    Say ''
    Say '==> Starting pgAdmin. Register the server once (right-click Servers -> Register -> Server):' Cyan
    Say "    Name: HPG    Host: localhost    Port: $port    Maintenance database: postgres    Username: postgres"
    Say '    Password: already on your clipboard - paste it with Ctrl+V and tick "Save password".'
    Start-Process -FilePath $pgAdmin
}

$t = $Target.Trim().ToLower()
if ($t -eq 'pgadmin') { Open-PgAdmin; exit 0 }
if ($t) {
    if ($databases -notcontains $t) { Say "Unknown database '$Target'. Choose one of: $($databases -join ', ')" Red; exit 1 }
    Open-Psql $t; exit 0
}

$where = if ($mode -eq 'docker') { 'inside the Postgres container' } else { "localhost:$port" }
while ($true) {
    Say ''
    Say "HPG databases ($where)" Green
    for ($i = 0; $i -lt $databases.Count; $i++) { Say ("  {0}  {1}" -f ($i + 1), $databases[$i]) }
    Say '  P  open pgAdmin'
    Say '  Q  quit'
    $choice = (Read-Host 'Choose').Trim().ToUpper()
    if ($choice -eq 'Q' -or $choice -eq '') { break }
    if ($choice -eq 'P') { Open-PgAdmin; continue }
    $n = 0
    if ([int]::TryParse($choice, [ref]$n) -and $n -ge 1 -and $n -le $databases.Count) { Open-Psql $databases[$n - 1] }
    else { Say 'Type a number from the list, P or Q.' Yellow }
}
