# Shares the running HPG dashboard on the internet through a free Cloudflare quick tunnel.
# Launched by share-hpg.bat (double-click it) after start-hpg.bat has started the project.
#
# What it does:
#   1. installs cloudflared with winget if it is missing;
#   2. starts a tunnel to the dashboard (http://localhost:8090) and reads its public address,
#      a random https://<words>.trycloudflare.com; no Cloudflare account or domain is needed;
#   3. points the patient payment links (checkoutUrl) at that address and restarts payment-service.
# Only the dashboard is shared; it forwards /api, /oauth2 and /checkout to the API gateway. Postgres, Kafka,
# Mailpit and the services stay private. The address works while this PC is on (closing the window does not
# stop it), and it changes every time the tunnel starts.
#
# -Stop (unshare-hpg.bat): stops the tunnel and points payment links back at localhost.
param([switch]$Stop)

$ErrorActionPreference = 'Continue'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Set-Location $root
$envFile = Join-Path $root 'deploy\env\.env'
$pidFile = Join-Path $root 'deploy\env\.tunnel.pid'
$logOut = Join-Path $env:TEMP 'hpg-tunnel.out.log'
$logErr = Join-Path $env:TEMP 'hpg-tunnel.log'
$dashboard = 'http://localhost:8090'
$localCheckout = 'http://localhost:8080/checkout'

function Step($text) { Write-Host ""; Write-Host "==> $text" -ForegroundColor Cyan }
function Fail($text) { Write-Host ""; Write-Host "ERROR: $text" -ForegroundColor Red; exit 1 }

function Stop-Tunnel {
    if (Test-Path $pidFile) {
        $old = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
        if ($old) {
            $p = Get-Process -Id ([int]$old) -ErrorAction SilentlyContinue
            if ($p -and $p.ProcessName -like 'cloudflared*') { Stop-Process -Id $p.Id -Force; Write-Host 'Stopped the previous tunnel.' }
        }
        Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
    }
}

# Sets KEY=value in deploy\env\.env (or removes it when value is $null), keeping LF endings and no BOM.
function Set-EnvValue($key, $value) {
    $lines = @(Get-Content $envFile | Where-Object { $_ -notmatch "^$key=" })
    if ($null -ne $value) { $lines += "$key=$value" }
    [IO.File]::WriteAllText($envFile, (($lines -join "`n") + "`n"), (New-Object Text.UTF8Encoding $false))
}

function Restart-PaymentService {
    Write-Host 'Restarting payment-service so new payment links use the new address...'
    & docker compose -f deploy/docker-compose.yml --profile infra --profile core up -d --no-deps --force-recreate --wait payment-service
    if ($LASTEXITCODE -ne 0) { Write-Host 'payment-service did not restart cleanly: docker compose -f deploy/docker-compose.yml logs payment-service' -ForegroundColor Yellow }
}

if (-not (Test-Path $envFile)) { Fail 'deploy\env\.env not found. Start the project first with start-hpg.bat.' }

if ($Stop) {
    Step 'Stopping the public link'
    Stop-Tunnel
    Set-EnvValue 'HPG_CHECKOUT_BASE_URL' $null
    Restart-PaymentService
    Write-Host 'The project is private again (http://localhost:8090).' -ForegroundColor Green
    exit 0
}

# ---------------------------------------------------------------- 1. Is the project running?
Step 'Checking that the dashboard is running'
try {
    Invoke-WebRequest $dashboard -UseBasicParsing -TimeoutSec 10 | Out-Null
} catch {
    Fail "The dashboard is not answering on $dashboard. Start the project with start-hpg.bat first, then run this again."
}
Write-Host 'Dashboard is up.'

# ---------------------------------------------------------------- 2. cloudflared
Step 'Looking for cloudflared'
function Find-Cloudflared {
    $c = Get-Command cloudflared -ErrorAction SilentlyContinue
    if ($c) { return $c.Source }
    foreach ($p in @("$env:ProgramFiles\cloudflared\cloudflared.exe", "${env:ProgramFiles(x86)}\cloudflared\cloudflared.exe",
                     "$env:LOCALAPPDATA\Microsoft\WinGet\Links\cloudflared.exe")) {
        if ($p -and (Test-Path $p)) { return $p }
    }
    return $null
}
$cf = Find-Cloudflared
if (-not $cf) {
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        Fail 'cloudflared is not installed and winget is not available. Install it from https://github.com/cloudflare/cloudflared/releases (cloudflared-windows-amd64.msi), then run this again.'
    }
    Write-Host 'Installing cloudflared with winget (one time)...'
    & winget install --id Cloudflare.cloudflared -e --accept-source-agreements --accept-package-agreements
    $cf = Find-Cloudflared
    if (-not $cf) { Fail 'cloudflared was installed but not found yet. Close this window and double-click share-hpg.bat again.' }
}
Write-Host "Using $cf"

# ---------------------------------------------------------------- 3. Start the tunnel
Step 'Starting the Cloudflare tunnel'
Stop-Tunnel
Remove-Item $logErr, $logOut -Force -ErrorAction SilentlyContinue
# A hidden window of its own, so the tunnel keeps running after this window is closed.
$startArgs = @{ FilePath = $cf; ArgumentList = @('tunnel', '--no-autoupdate', '--url', $dashboard)
                RedirectStandardError = $logErr; RedirectStandardOutput = $logOut; PassThru = $true }
if ($env:OS -eq 'Windows_NT') { $startArgs.WindowStyle = 'Hidden' }
$proc = Start-Process @startArgs
if (-not $proc) { Fail "Could not start $cf." }
Set-Content -Path $pidFile -Value $proc.Id -Encoding ascii

$url = $null
for ($i = 0; $i -lt 60 -and -not $url; $i++) {
    Start-Sleep -Seconds 1
    if ($proc.HasExited) { break }
    $logs = @($logErr, $logOut) | Where-Object { Test-Path $_ }
    if (-not $logs) { continue }
    $m = Select-String -Path $logs -Pattern 'https://[a-z0-9-]+\.trycloudflare\.com' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($m) { $url = $m.Matches[0].Value }
}
if (-not $url) {
    Stop-Tunnel
    Write-Host ''
    Get-Content $logErr -Tail 15 -ErrorAction SilentlyContinue
    Fail "The tunnel did not start (log above, full log: $logErr). If it mentions config.yml, rename %USERPROFILE%\.cloudflared\config.yml and try again."
}
Write-Host "Tunnel is up: $url"

# ---------------------------------------------------------------- 4. Payment links
Step 'Pointing patient payment links at the public address'
Set-EnvValue 'HPG_CHECKOUT_BASE_URL' "$url/checkout"
Restart-PaymentService

# ---------------------------------------------------------------- 5. Done
$opsSecret = (Get-Content $envFile | Where-Object { $_ -match '^HPG_OPS_CLIENT_SECRET=' }) -replace '^HPG_OPS_CLIENT_SECRET=', ''
Write-Host ''
Write-Host "HPG is public at:  $url" -ForegroundColor Green
Write-Host ''
Write-Host 'Anyone with this link can open the dashboard. Sign in as Operations with:'
Write-Host '  Client ID:     ops-console'
Write-Host "  Client secret: $opsSecret"
Write-Host 'Give the secret only to people you trust. Payments are SIMULATED - no real money moves.'
Write-Host ''
Write-Host 'The link keeps working after you close this window, while this PC is on and the project is running.'
Write-Host 'It is a new address every time you share.'
Write-Host 'To stop sharing: double-click unshare-hpg.bat (stop-hpg.bat also stops it).'
Start-Process $url
