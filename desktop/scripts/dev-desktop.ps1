param(
    [switch]$SkipBuild,
    [switch]$SkipBackend,
    [switch]$SkipFrontend,
    [string]$JavaHome
)

$ErrorActionPreference = "Stop"

$desktopDir = Split-Path -Parent $PSScriptRoot
$repoDir = Split-Path -Parent $desktopDir
$serverDir = Join-Path $repoDir "server"
$clientLink = Join-Path $repoDir "client"
$clientDir = $clientLink

$clientItem = Get-Item -LiteralPath $clientLink -ErrorAction Stop
if ($clientItem.Target) {
    $clientDir = $clientItem.Target
}

function Resolve-JdkHome {
    param([string]$Explicit)
    $candidates = @()
    if ($Explicit) { $candidates += $Explicit }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $adoptium = Get-ChildItem -Path "C:\Program Files\Eclipse Adoptium" -Directory -Filter "jdk-17*" -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending |
        Select-Object -ExpandProperty FullName
    if ($adoptium) { $candidates += $adoptium }
    $javaCmd = (where.exe java 2>$null | Select-Object -First 1)
    if ($javaCmd) {
        $candidates += (Split-Path -Parent (Split-Path -Parent $javaCmd))
    }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path (Join-Path $candidate "bin\java.exe"))) {
            return $candidate
        }
    }
    throw "未找到可用 JDK，请传入 -JavaHome 或设置 JAVA_HOME。"
}

$resolvedJavaHome = Resolve-JdkHome -Explicit $JavaHome
$env:JAVA_HOME = $resolvedJavaHome
$env:SUJISTUDY_DESKTOP_DEV_MODE = "1"
Write-Host "[desktop-dev] 使用 JDK：$resolvedJavaHome"

if (-not $SkipBuild -and -not $SkipBackend) {
    Write-Host "[desktop-dev] 构建后端 JAR（跳过测试）..."
    Push-Location $serverDir
    try {
        & .\mvnw.cmd -o -q -DskipTests package
        if ($LASTEXITCODE -ne 0) {
            & .\mvnw.cmd -DskipTests package
            if ($LASTEXITCODE -ne 0) { throw "后端构建失败。" }
        }
    } finally {
        Pop-Location
    }
}

if (-not $SkipBuild -and -not $SkipFrontend) {
    Write-Host "[desktop-dev] 构建前端静态产物（$clientDir）..."
    Push-Location $clientDir
    try {
        & npm.cmd run build
        if ($LASTEXITCODE -ne 0) { throw "前端构建失败。" }
    } finally {
        Pop-Location
    }
}

$srcElectronDist = Join-Path $desktopDir "node_modules\electron\dist"
$srcElectronExe = Join-Path $srcElectronDist "electron.exe"
if (-not (Test-Path $srcElectronExe)) {
    throw "未找到 Electron 可执行文件，请先在 desktop 目录执行 npm install。"
}

function Resolve-DevElectronExe {
    param(
        [string]$SourceDist,
        [string]$SourceExe
    )
    $aclText = (& icacls $SourceExe 2>$null) -join "`n"
    if ($aclText -notmatch "Low Mandatory Level") {
        return $SourceExe
    }
    $cacheRoot = Join-Path $env:LOCALAPPDATA "SujiStudyAI-Dev\electron"
    $cachedExe = Join-Path $cacheRoot "electron.exe"
    $srcVersion = (Get-Content (Join-Path $SourceDist "version") -Raw -ErrorAction SilentlyContinue).Trim()
    $dstVersion = (Get-Content (Join-Path $cacheRoot "version") -Raw -ErrorAction SilentlyContinue).Trim()
    if (-not (Test-Path $cachedExe) -or $srcVersion -ne $dstVersion) {
        Write-Host "[desktop-dev] 检测到仓库目录带有 Low Mandatory Level 标记，同步 Electron 到 $cacheRoot ..."
        if (Test-Path $cacheRoot) {
            Remove-Item -Path $cacheRoot -Recurse -Force
        }
        New-Item -ItemType Directory -Force -Path $cacheRoot | Out-Null
        Copy-Item -Path "$SourceDist\*" -Destination $cacheRoot -Recurse -Force
    }
    return $cachedExe
}

$electronExe = Resolve-DevElectronExe -SourceDist $srcElectronDist -SourceExe $srcElectronExe
Write-Host "[desktop-dev] 直接启动桌面端（跳过 jlink 与 NSIS 打包，读取 server/target 与 client/dist）..."
Write-Host "[desktop-dev] Electron：$electronExe"
Push-Location $desktopDir
try {
    & $electronExe $desktopDir
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
