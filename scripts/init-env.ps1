param(
    [switch]$Force
)

$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$InfraExample = Join-Path $RootDir "infra\.env.example"
$InfraEnv = Join-Path $RootDir "infra\.env"
$ServerExample = Join-Path $RootDir "server\.env.example"
$ServerEnv = Join-Path $RootDir "server\.env"

function New-RandomHex {
    param([int]$Length)
    $bytes = New-Object byte[] ($Length / 2)
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    return ([System.BitConverter]::ToString($bytes) -replace "-", "").ToLowerInvariant()
}

function Render-EnvFromTemplate {
    param(
        [string]$TemplatePath,
        [hashtable]$Values
    )
    $lines = Get-Content -Path $TemplatePath -Encoding UTF8
    $rendered = foreach ($line in $lines) {
        $updated = $line
        foreach ($key in $Values.Keys) {
            if ($line -match "^$([regex]::Escape($key))=") {
                $updated = "$key=$($Values[$key])"
                break
            }
        }
        $updated
    }
    return ($rendered -join "`n") + "`n"
}

function Write-Utf8NoBom {
    param(
        [string]$Path,
        [string]$Content
    )
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $Content, $utf8NoBom)
}

if ((-not $Force) -and (Test-Path $InfraEnv) -and (Test-Path $ServerEnv)) {
    Write-Host "已存在 infra/.env 与 server/.env，跳过生成。如需重新生成请追加 -Force 参数。"
    exit 0
}

$secrets = @{
    SUJISTUDY_DB_PASSWORD       = New-RandomHex -Length 32
    SUJISTUDY_REDIS_PASSWORD    = New-RandomHex -Length 32
    SUJISTUDY_RABBITMQ_PASSWORD = New-RandomHex -Length 32
    SUJISTUDY_MINIO_SECRET_KEY  = New-RandomHex -Length 32
    SUJISTUDY_JWT_SECRET        = New-RandomHex -Length 64
    SUJISTUDY_SECRET_KEY        = New-RandomHex -Length 64
    SUJISTUDY_ADMIN_TOKEN       = New-RandomHex -Length 64
}

if ($Force -or (-not (Test-Path $InfraEnv))) {
    $infraContent = Render-EnvFromTemplate -TemplatePath $InfraExample -Values $secrets
    Write-Utf8NoBom -Path $InfraEnv -Content $infraContent
    Write-Host "已生成 infra/.env"
} else {
    Write-Host "已存在 infra/.env，保留现有文件（追加 -Force 可覆盖）。"
}

if ($Force -or (-not (Test-Path $ServerEnv))) {
    $serverContent = Render-EnvFromTemplate -TemplatePath $ServerExample -Values $secrets
    Write-Utf8NoBom -Path $ServerEnv -Content $serverContent
    Write-Host "已生成 server/.env"
} else {
    Write-Host "已存在 server/.env，保留现有文件（追加 -Force 可覆盖）。"
}
