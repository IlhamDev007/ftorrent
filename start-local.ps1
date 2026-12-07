param(
    [string]$Python = (Join-Path $PSScriptRoot 'venv\Scripts\python.exe'),
    [ValidateRange(1, 65535)]
    [int]$ApiPort = 8765,
    [ValidateRange(1, 65535)]
    [int]$WebPort = 5173
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$apiUrl = "http://127.0.0.1:$ApiPort"
$webUrl = "http://127.0.0.1:$WebPort"

function Test-ListeningPort([int]$Port) {
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        $client.Connect('127.0.0.1', $Port)
        return $true
    }
    catch [System.Net.Sockets.SocketException] {
        return $false
    }
    finally {
        $client.Dispose()
    }
}

function Test-Ftorrent {
    try {
        $page = Invoke-WebRequest -UseBasicParsing -Uri "$webUrl/" -TimeoutSec 2
        if ($page.Content -notlike '*<title>Ftorrent | Download Manager</title>*') { return $false }

        $api = Invoke-RestMethod -Uri "$apiUrl/api/health" -TimeoutSec 2
        if ($api.mode -ne 'hosted') { return $false }

        $proxied = Invoke-RestMethod -Uri "$webUrl/api/health" -TimeoutSec 2
        return $proxied.status -eq 'ok' -and $proxied.mode -eq 'hosted'
    }
    catch {
        return $false
    }
}

function Test-LegacyFtorrent {
    try {
        $page = Invoke-WebRequest -UseBasicParsing -Uri "$webUrl/" -TimeoutSec 2
        if ($page.Content -notlike '*<title>Ftorrent | Download Manager</title>*') { return $false }
        $api = Invoke-RestMethod -Uri "$apiUrl/api/config" -TimeoutSec 2
        $proxied = Invoke-RestMethod -Uri "$webUrl/api/config" -TimeoutSec 2
        return [bool]$api.destination -and $api.destination -eq $proxied.destination
    }
    catch {
        return $false
    }
}

function Assert-ServiceRunning($Process, [string]$Name, [string]$ErrorLog) {
    if ($Process.HasExited) {
        $detail = (Get-Content -LiteralPath $ErrorLog -Tail 10 -ErrorAction SilentlyContinue) -join [Environment]::NewLine
        throw "Ftorrent $Name exited with code $($Process.ExitCode). See $ErrorLog.`n$detail"
    }
}

if ($ApiPort -eq $WebPort) { throw 'The API and web ports must be different.' }
$apiInUse = Test-ListeningPort $ApiPort
$webInUse = Test-ListeningPort $WebPort
if ($apiInUse -and $webInUse -and (Test-Ftorrent)) {
    Write-Host "Ftorrent is already running at $webUrl/"
    return
}
if ($apiInUse -and $webInUse -and (Test-LegacyFtorrent)) {
    throw "An older Ftorrent instance is running at $webUrl/. Stop it in the window that launched it, then run this script again. You can also use unused -ApiPort and -WebPort values to run both versions."
}
if ($apiInUse -or $webInUse) {
    $occupied = @()
    if ($apiInUse) { $occupied += "API port $ApiPort" }
    if ($webInUse) { $occupied += "web port $WebPort" }
    throw "In use: $($occupied -join ' and '). Stop the existing service or pass unused -ApiPort and -WebPort values."
}

$frontend = Join-Path $PSScriptRoot 'frontend'
$vite = Join-Path $frontend 'node_modules\vite\bin\vite.js'
if (-not (Test-Path -LiteralPath $Python -PathType Leaf) -or -not (Test-Path -LiteralPath $vite -PathType Leaf)) {
    throw 'Set up the Python and frontend dependencies using docs/development.md first.'
}
$Python = (Resolve-Path -LiteralPath $Python).Path
$node = (Get-Command node.exe).Source
$logPath = Join-Path $PSScriptRoot '.ftorrent-local'
if ($ApiPort -ne 8765 -or $WebPort -ne 5173) {
    $logPath = Join-Path $logPath "ports-$ApiPort-$WebPort"
}
$log = New-Item -ItemType Directory -Path $logPath -Force
$apiErrorLog = Join-Path $log.FullName 'api-error.log'
$webErrorLog = Join-Path $log.FullName 'web-error.log'
$backend = $null
$web = $null
$ready = $false
$oldBackendUrl = $env:FTORRENT_BACKEND_URL
$oldOrigins = $env:FTORRENT_ORIGINS
$env:FTORRENT_BACKEND_URL = $apiUrl
$env:FTORRENT_ORIGINS = "$webUrl,http://127.0.0.1:4173"

try {
    $backend = Start-Process -FilePath $Python -ArgumentList @('-m', 'uvicorn', 'cloud_api:app', '--host', '127.0.0.1', '--port', $ApiPort, '--no-access-log') `
        -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $log.FullName 'api.log') -RedirectStandardError $apiErrorLog
    $web = Start-Process -FilePath $node -ArgumentList @('node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', $WebPort, '--strictPort') `
        -WorkingDirectory $frontend -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $log.FullName 'web.log') -RedirectStandardError $webErrorLog

    $deadline = [DateTime]::UtcNow.AddSeconds(20)
    do {
        Assert-ServiceRunning $backend 'backend' $apiErrorLog
        Assert-ServiceRunning $web 'frontend' $webErrorLog
        $ready = Test-Ftorrent
        if (-not $ready) { Start-Sleep -Milliseconds 300 }
    } until ($ready -or [DateTime]::UtcNow -ge $deadline)
    if (-not $ready) { throw "Ftorrent did not become ready. See the logs in $($log.FullName)." }

    Write-Host "Ftorrent: $webUrl/"
    Write-Host "Logs: $($log.FullName)"
    Write-Host 'Press Ctrl+C to stop both services.'
    while ($true) {
        Start-Sleep -Milliseconds 500
        Assert-ServiceRunning $backend 'backend' $apiErrorLog
        Assert-ServiceRunning $web 'frontend' $webErrorLog
    }
}
finally {
    foreach ($process in @($web, $backend)) {
        if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id }
    }
    $env:FTORRENT_BACKEND_URL = $oldBackendUrl
    $env:FTORRENT_ORIGINS = $oldOrigins
}
