$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$kit = Join-Path $root 'tools\mineru\.venv\Scripts\mineru-kit.exe'
$apiLog = Join-Path $env:TEMP 'sujistudy-mineru-api'
$parseLog = Join-Path $env:TEMP 'sujistudy-mineru-parse'
$logs = "api-server logs: $apiLog.out.log / $apiLog.err.log; file-parse-server logs: $parseLog.out.log / $parseLog.err.log"
if (-not (Test-Path $kit)) {
    throw "mineru-kit not found: $kit ($logs)"
}

$env:MINERU_TELEMETRY_DISABLED = '1'
# 默认状态库位于 ~/.mineru，损坏时 file-parse-server 会因 disk I/O error 起不来，改放到临时目录。
if (-not $env:MINERU_HOME) {
    $env:MINERU_HOME = Join-Path $env:TEMP 'sujistudy-mineru-home'
}

function Test-Port([int]$port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.Connect('127.0.0.1', $port)
        return $client.Connected
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Start-Mineru([string]$name, [string]$arguments, [string]$logBase) {
    # Keep blobs and the lock file under tools/mineru instead of the repo root.
    $workDir = Join-Path $root 'tools\mineru'
    Start-Process -FilePath $kit -ArgumentList ($arguments -split '\s+') `
        -WorkingDirectory $workDir -WindowStyle Hidden `
        -RedirectStandardOutput "$logBase.out.log" -RedirectStandardError "$logBase.err.log" | Out-Null
    Write-Output "started $name"
}

function Wait-Port([int]$port, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Port $port) {
            return $true
        }
        Start-Sleep -Milliseconds 500
    }
    return (Test-Port $port)
}

if (Test-Port 8100) {
    Write-Output 'api-server already listening on 127.0.0.1:8100'
} else {
    Start-Mineru 'api-server' 'api-server --host 127.0.0.1 --port 8100 --tier standard' $apiLog
    if (-not (Wait-Port 8100 90)) {
        throw "api-server did not listen on 127.0.0.1:8100 within 90s, check $logs"
    }
    Write-Output 'api-server listening on 127.0.0.1:8100'
}

if (Test-Port 8101) {
    Write-Output 'file-parse-server already listening on 127.0.0.1:8101'
} else {
    Start-Mineru 'file-parse-server' 'file-parse-server --api-url http://127.0.0.1:8100 --host 127.0.0.1 --port 8101' $parseLog
    if (-not (Wait-Port 8101 90)) {
        throw "file-parse-server did not listen on 127.0.0.1:8101 within 90s, check $logs"
    }
    Write-Output 'file-parse-server listening on 127.0.0.1:8101'
}

Write-Output $logs
