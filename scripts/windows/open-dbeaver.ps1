# Opens HPG's Postgres databases in DBeaver. Launched by open-dbeaver.bat.
#
#   open-dbeaver.bat                 menu: pick one database, or all six
#   open-dbeaver.bat payment_db      straight to payment_db (SQL editor open)
#   open-dbeaver.bat all             all six databases
#
# Each database opens as a temporary DBeaver connection in an "HPG" folder: connected, with an SQL editor, as the
# Postgres superuser "postgres" (password from deploy\env\.env). Temporary means nothing is saved in DBeaver, so
# running this again never piles up duplicate connections and a changed password is picked up. Uses DBeaver's
# documented "-con" command-line option. Needs the project running (start-hpg.bat or start-hpg-lite.bat) and
# DBeaver Community installed (https://dbeaver.io/download/ or: winget install dbeaver.dbeaver).
param([string]$Target = '')

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $root
$databases = @('merchant_db', 'payment_db', 'refund_db', 'transaction_db', 'notification_db', 'recon_db')
function Say([string]$text, [string]$color = 'Gray') { Write-Host $text -ForegroundColor $color }
function Fail([string]$text) { Write-Host ''; Write-Host "ERROR: $text" -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------- Password (superuser "postgres")
$password = $null
$envFile = Join-Path $root 'deploy\env\.env'
if (Test-Path $envFile) {
    $line = Get-Content $envFile | Where-Object { $_ -match '^POSTGRES_PASSWORD=' } | Select-Object -First 1
    if ($line) { $password = $line.Substring('POSTGRES_PASSWORD='.Length).Trim() }
}
if (-not $password) {
    Fail 'deploy\env\.env has no POSTGRES_PASSWORD. Start the project first with start-hpg.bat (or start-hpg-lite.bat).'
}

# ---------------------------------------------------------------- Is Postgres reachable on localhost:5432?
$client = New-Object Net.Sockets.TcpClient
try {
    $wait = $client.BeginConnect('localhost', 5432, $null, $null)
    if (-not $wait.AsyncWaitHandle.WaitOne(3000) -or -not $client.Connected) { throw 'closed' }
} catch {
    Fail 'Nothing is listening on localhost:5432. Start the project first (start-hpg.bat or start-hpg-lite.bat).'
} finally { $client.Close() }

# ---------------------------------------------------------------- DBeaver
$dbeaver = $null
$cmd = Get-Command dbeaver -ErrorAction SilentlyContinue
if ($cmd) { $dbeaver = $cmd.Source }
foreach ($p in @("$env:ProgramFiles\DBeaver\dbeaver.exe", "$env:LOCALAPPDATA\DBeaver\dbeaver.exe",
                 "${env:ProgramFiles(x86)}\DBeaver\dbeaver.exe", "$env:LOCALAPPDATA\Programs\DBeaver\dbeaver.exe")) {
    if (-not $dbeaver -and $p -and (Test-Path $p)) { $dbeaver = $p }
}
if (-not $dbeaver) {
    Fail ('DBeaver was not found. Install DBeaver Community from https://dbeaver.io/download/' + [Environment]::NewLine +
          '       (or run: winget install dbeaver.dbeaver), then run this again.')
}

# ---------------------------------------------------------------- Which databases?
if (-not $Target) {
    Say 'Open which HPG database in DBeaver?' Cyan
    for ($i = 0; $i -lt $databases.Count; $i++) { Say ("  {0}. {1}" -f ($i + 1), $databases[$i]) }
    Say '  7. all of them'
    $choice = (Read-Host 'Number').Trim()
    if ($choice -eq '7') { $Target = 'all' }
    elseif ($choice -match '^[1-6]$') { $Target = $databases[[int]$choice - 1] }
    else { Fail "No such choice: $choice" }
}
if ($Target -eq 'all') { $selected = $databases }
elseif ($databases -contains $Target) { $selected = @($Target) }
else { Fail "Unknown database '$Target'. Use one of: $($databases -join ', '), all" }

# ---------------------------------------------------------------- Open them
function Open-InDBeaver([string]$db) {
    $con = "driver=postgresql|host=localhost|port=5432|database=$db|user=postgres|password=$password" +
           "|name=HPG $db|folder=HPG|openConsole=true"
    # Start-Process joins arguments with spaces and does not quote them: quote the -con value ourselves.
    Start-Process -FilePath $dbeaver -ArgumentList @('-con', "`"$con`"", '-bringToFront') | Out-Null
}

$wasRunning = [bool](Get-Process dbeaver -ErrorAction SilentlyContinue)
$first = $true
foreach ($db in $selected) {
    Say "Opening $db ..." Green
    Open-InDBeaver $db
    if ($first -and -not $wasRunning -and $selected.Count -gt 1) {
        # The first call starts DBeaver; the others are handed to that running window, so wait until it is up.
        Say 'Waiting for DBeaver to start...'
        for ($i = 0; $i -lt 90; $i++) {
            Start-Sleep -Seconds 1
            $p = Get-Process dbeaver -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 }
            if ($p) { break }
        }
        Start-Sleep -Seconds 5
    } elseif ($selected.Count -gt 1) {
        Start-Sleep -Seconds 2
    }
    $first = $false
}
Say ''
Say 'In DBeaver: Database Navigator > HPG > the database > Schemas > public > Tables (double-click a table, Data tab).' Cyan
Say 'These connections are temporary: they disappear when DBeaver closes; run this again to reopen them.'
Say 'You are connected as the "postgres" superuser: you can change data, so be careful.' Yellow
