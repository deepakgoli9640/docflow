# Stops every HPG container. Launched by stop-hpg.bat. Data is kept (the database volume is not removed).
Set-Location (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path

# Stop the public link (share-hpg.bat), if one is running, and point payment links back at localhost.
$pidFile = 'deploy\env\.tunnel.pid'
if (Test-Path $pidFile) {
    $p = Get-Process -Id ([int](Get-Content $pidFile | Select-Object -First 1)) -ErrorAction SilentlyContinue
    if ($p -and $p.ProcessName -like 'cloudflared*') { Stop-Process -Id $p.Id -Force; Write-Host 'Stopped the public link.' }
    Remove-Item $pidFile -Force
}
$envFile = 'deploy\env\.env'
if ((Test-Path $envFile) -and (Select-String -Path $envFile -Pattern '^HPG_CHECKOUT_BASE_URL=.*trycloudflare' -Quiet)) {
    $lines = @(Get-Content $envFile | Where-Object { $_ -notmatch '^HPG_CHECKOUT_BASE_URL=' })
    [IO.File]::WriteAllText((Resolve-Path $envFile), (($lines -join "`n") + "`n"), (New-Object Text.UTF8Encoding $false))
}

& docker compose -f deploy/docker-compose.yml --profile '*' down
if ($LASTEXITCODE -ne 0) { Write-Host 'Could not stop the containers. Is Docker Desktop running?' -ForegroundColor Red; exit 1 }
Write-Host 'All containers stopped.' -ForegroundColor Green
