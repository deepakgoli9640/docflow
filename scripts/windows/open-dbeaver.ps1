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
# Looks where Windows itself records the installation, so any install folder works:
#   remembered path (deploy\env\.dbeaver-path) or $env:DBEAVER, PATH, usual folders, App Paths registry key,
#   installed-programs list (registry), Start menu and desktop shortcuts. Asks once if all of that fails.
$pathFile = Join-Path $root 'deploy\env\.dbeaver-path'

function Resolve-DBeaverExe([string]$candidate) {
    if (-not $candidate) { return $null }
    $c = $candidate.Trim().Trim('"')
    $c = $c -replace ',\s*-?\d+$', ''          # DisplayIcon values look like "C:\...\dbeaver.exe,0"
    $c = [Environment]::ExpandEnvironmentVariables($c)
    if (-not $c) { return $null }
    if (Test-Path -LiteralPath $c -PathType Container) { $c = Join-Path $c 'dbeaver.exe' }
    if ((Test-Path -LiteralPath $c -PathType Leaf) -and ((Split-Path $c -Leaf) -match '^dbeaver(c)?\.exe$')) {
        return (Resolve-Path -LiteralPath $c).Path
    }
    return $null
}

function Find-DBeaver {
    $candidates = New-Object System.Collections.Generic.List[string]
    if (Test-Path $pathFile) { $candidates.Add((Get-Content $pathFile -ErrorAction SilentlyContinue | Select-Object -First 1)) }
    if ($env:DBEAVER) { $candidates.Add($env:DBEAVER) }
    foreach ($name in 'dbeaver.exe', 'dbeaver') {
        $cmd = Get-Command $name -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($cmd) { $candidates.Add($cmd.Source) }
    }
    foreach ($p in @("$env:ProgramFiles\DBeaver", "${env:ProgramFiles(x86)}\DBeaver", "$env:LOCALAPPDATA\DBeaver",
                     "$env:LOCALAPPDATA\Programs\DBeaver", "$env:USERPROFILE\scoop\apps\dbeaver\current",
                     "$env:ProgramData\chocolatey\lib\dbeaver\tools\dbeaver")) { $candidates.Add($p) }
    foreach ($c in $candidates) { $exe = Resolve-DBeaverExe $c; if ($exe) { return $exe } }

    # Registry: App Paths and the installed-programs list (HKLM, 32-bit view, and per-user installs).
    try {
        foreach ($k in 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\dbeaver.exe',
                       'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\dbeaver.exe') {
            $v = (Get-ItemProperty -Path $k -ErrorAction SilentlyContinue).'(default)'
            $exe = Resolve-DBeaverExe $v; if ($exe) { return $exe }
        }
        foreach ($k in 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*',
                       'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*',
                       'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*') {
            foreach ($app in (Get-ItemProperty -Path $k -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -like '*DBeaver*' })) {
                foreach ($v in @($app.InstallLocation, $app.DisplayIcon)) {
                    $exe = Resolve-DBeaverExe $v; if ($exe) { return $exe }
                }
                if ($app.UninstallString) {
                    $exe = Resolve-DBeaverExe (Split-Path ($app.UninstallString.Trim('"') -replace '"\s.*$', '') -Parent)
                    if ($exe) { return $exe }
                }
            }
        }
    } catch { }

    # Start menu and desktop shortcuts.
    try {
        $shell = New-Object -ComObject WScript.Shell
        $dirs = @("$env:ProgramData\Microsoft\Windows\Start Menu\Programs", "$env:APPDATA\Microsoft\Windows\Start Menu\Programs",
                  [Environment]::GetFolderPath('Desktop'), "$env:PUBLIC\Desktop")
        foreach ($d in $dirs) {
            if (-not $d -or -not (Test-Path $d)) { continue }
            foreach ($lnk in (Get-ChildItem -Path $d -Filter '*DBeaver*.lnk' -Recurse -ErrorAction SilentlyContinue)) {
                $exe = Resolve-DBeaverExe $shell.CreateShortcut($lnk.FullName).TargetPath
                if ($exe) { return $exe }
            }
        }
    } catch { }
    return $null
}

$dbeaver = Find-DBeaver
if (-not $dbeaver) {
    Say 'Could not find DBeaver automatically.' Yellow
    Say 'Find it: Windows key, type DBeaver, right-click > Open file location (again on the shortcut if needed),'
    Say 'then copy the folder that contains dbeaver.exe from the address bar.'
    $answer = Read-Host 'Paste the folder or the full path of dbeaver.exe (Enter to cancel)'
    $dbeaver = Resolve-DBeaverExe $answer
    if (-not $dbeaver) {
        Fail ('DBeaver was not found. Install DBeaver Community from https://dbeaver.io/download/' + [Environment]::NewLine +
              '       (or run: winget install dbeaver.dbeaver), then run this again.')
    }
}
# Remember it, so the next run finds it straight away (the file is git-ignored).
try { Set-Content -Path $pathFile -Value $dbeaver -Encoding ascii -ErrorAction Stop } catch { }
Say "Using DBeaver: $dbeaver"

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
