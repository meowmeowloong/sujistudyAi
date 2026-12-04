$ErrorActionPreference = 'Stop'

$targets = Get-CimInstance Win32_Process | Where-Object {
    $_.CommandLine -and $_.CommandLine -match 'mineru-kit' -and
    ($_.CommandLine -match 'api-server' -or $_.CommandLine -match 'file-parse-server')
}

if (-not $targets) {
    Write-Output 'mineru sidecars are not running'
    exit 0
}

foreach ($target in $targets) {
    try {
        Stop-Process -Id $target.ProcessId -Force
        Write-Output "stopped $($target.ProcessId)"
    } catch {
        Write-Output "failed to stop $($target.ProcessId): $($_.Exception.Message)"
    }
}
