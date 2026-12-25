[CmdletBinding()]
param(
    [switch]$SkipBackend,
    [switch]$SkipFrontend,
    [switch]$SkipJlink,
    [switch]$SkipElectron,
    [string]$JavaHome
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

$ScriptDir = $PSScriptRoot
$DesktopDir = Split-Path -Parent $ScriptDir
$RepoRoot = Split-Path -Parent $DesktopDir
$ResourcesDir = Join-Path $DesktopDir 'resources'
$AppJar = Join-Path $ResourcesDir 'app.jar'
$ClientDestination = Join-Path $ResourcesDir 'client'
$JreOutput = Join-Path $ResourcesDir 'jre'

function Write-Step {
    param([string]$Message)
    Write-Host "[desktop] $Message"
}

function Normalize-DirectoryPath {
    param([string]$Value)
    if ([string]::IsNullOrWhiteSpace($Value)) {
        return ''
    }
    return $Value.Trim().Trim([char]'"')
}

function Test-JdkHome {
    param([string]$Candidate)
    $root = Normalize-DirectoryPath $Candidate
    if ([string]::IsNullOrWhiteSpace($root)) {
        return $false
    }
    $binDir = Join-Path $root 'bin'
    $jdeps = Join-Path $binDir 'jdeps.exe'
    $jlink = Join-Path $binDir 'jlink.exe'
    return (Test-Path -LiteralPath $jdeps -PathType Leaf) -and (Test-Path -LiteralPath $jlink -PathType Leaf)
}

function Resolve-JdkHome {
    $candidates = New-Object System.Collections.Generic.List[string]

    if (-not [string]::IsNullOrWhiteSpace($JavaHome)) {
        $candidates.Add((Normalize-DirectoryPath $JavaHome))
    }
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $candidates.Add((Normalize-DirectoryPath $env:JAVA_HOME))
    }

    $adoptiumRoot = 'C:\Program Files\Eclipse Adoptium'
    if (Test-Path -LiteralPath $adoptiumRoot -PathType Container) {
        Get-ChildItem -LiteralPath $adoptiumRoot -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending |
            ForEach-Object { $candidates.Add($_.FullName) }
    }

    try {
        $whereJava = & where.exe java 2>$null
        if ($LASTEXITCODE -eq 0 -and $null -ne $whereJava) {
            foreach ($javaPath in @($whereJava)) {
                $cleanJava = ([string]$javaPath).Trim()
                if ([string]::IsNullOrWhiteSpace($cleanJava)) {
                    continue
                }
                $javaItem = Get-Item -LiteralPath $cleanJava -Force -ErrorAction SilentlyContinue
                if ($null -eq $javaItem) {
                    continue
                }
                $binDir = Split-Path -Parent $javaItem.FullName
                if ((Split-Path -Leaf $binDir) -ieq 'bin') {
                    $candidates.Add((Split-Path -Parent $binDir))
                }
            }
        }
    } catch {
        # where.exe 没有找到 java 时继续校验其他候选路径。
    }

    foreach ($candidate in $candidates) {
        $trimmed = Normalize-DirectoryPath $candidate
        if ([string]::IsNullOrWhiteSpace($trimmed)) {
            continue
        }
        try {
            $resolved = (Resolve-Path -LiteralPath $trimmed -ErrorAction Stop).Path
        } catch {
            continue
        }
        if (Test-JdkHome $resolved) {
            return $resolved
        }
    }

    throw '未找到 JDK 17（需要 bin\jdeps.exe 与 bin\jlink.exe）。请安装 JDK 17，或通过 -JavaHome 指定路径。'
}

function Resolve-PhysicalClientDir {
    $clientPath = Join-Path $RepoRoot 'client'
    if (-not (Test-Path -LiteralPath $clientPath -PathType Container)) {
        throw "客户端目录不存在：$clientPath"
    }

    $item = Get-Item -LiteralPath $clientPath -Force -ErrorAction SilentlyContinue
    if ($null -ne $item) {
        $targetProperty = $item.PSObject.Properties['Target']
        if ($null -ne $targetProperty -and $null -ne $targetProperty.Value) {
            $targetValue = @($targetProperty.Value) |
                Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_) } |
                Select-Object -First 1
            if ($null -ne $targetValue) {
                $targetText = [string]$targetValue
                if ($targetText.StartsWith('\\?\')) {
                    $targetText = $targetText.Substring(4)
                }
                if (-not [System.IO.Path]::IsPathRooted($targetText)) {
                    $targetText = Join-Path (Split-Path -Parent $clientPath) $targetText
                }
                if (Test-Path -LiteralPath $targetText -PathType Container) {
                    return (Resolve-Path -LiteralPath $targetText).Path
                }
            }
        }
    }

    return (Resolve-Path -LiteralPath $clientPath).Path
}

$jdkHome = Resolve-JdkHome
$binDir = Join-Path $jdkHome 'bin'
$jdepsExe = Join-Path $binDir 'jdeps.exe'
$jlinkExe = Join-Path $binDir 'jlink.exe'
if (-not (Test-Path -LiteralPath $jdepsExe -PathType Leaf) -or -not (Test-Path -LiteralPath $jlinkExe -PathType Leaf)) {
    throw "JDK 缺少 jdeps.exe 或 jlink.exe：$jdkHome"
}
Write-Step "使用 JDK：$jdkHome"

if (-not $SkipBackend) {
    Write-Step '构建后端 JAR（mvnw.cmd -DskipTests package）...'
    $serverDir = Join-Path $RepoRoot 'server'
    $mvnw = Join-Path $serverDir 'mvnw.cmd'
    if (-not (Test-Path -LiteralPath $mvnw -PathType Leaf)) {
        throw "未找到 Maven Wrapper：$mvnw"
    }

    Push-Location -LiteralPath $serverDir
    try {
        & $mvnw '-DskipTests' 'package'
        if ($LASTEXITCODE -ne 0) {
            throw "后端 Maven 构建失败（退出码 $LASTEXITCODE）"
        }
    } finally {
        Pop-Location
    }

    $targetDir = Join-Path $serverDir 'target'
    $jarFile = Get-ChildItem -LiteralPath $targetDir -Filter 'sujistudy-server-*.jar' -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notlike '*.original' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($null -eq $jarFile) {
        throw "未找到后端构建产物：$targetDir\sujistudy-server-*.jar"
    }

    New-Item -ItemType Directory -Path $ResourcesDir -Force | Out-Null
    Copy-Item -LiteralPath $jarFile.FullName -Destination $AppJar -Force
    Write-Step "后端 JAR 已复制：$AppJar"
} else {
    if (-not (Test-Path -LiteralPath $AppJar -PathType Leaf)) {
        $targetDir = Join-Path (Join-Path $RepoRoot 'server') 'target'
        $jarFile = $null
        if (Test-Path -LiteralPath $targetDir -PathType Container) {
            $jarFile = Get-ChildItem -LiteralPath $targetDir -Filter 'sujistudy-server-*.jar' -File -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -notlike '*.original' } |
                Sort-Object LastWriteTime -Descending |
                Select-Object -First 1
        }
        if ($null -eq $jarFile) {
            throw "缺少后端 JAR：$AppJar，且未找到已构建的后端 JAR：$targetDir\sujistudy-server-*.jar。请先构建后端，或移除 -SkipBackend。"
        }
        New-Item -ItemType Directory -Path $ResourcesDir -Force | Out-Null
        Copy-Item -LiteralPath $jarFile.FullName -Destination $AppJar -Force
        Write-Step "已复用后端构建产物：$($jarFile.FullName) -> $AppJar"
    }
}

if (-not $SkipFrontend) {
    $physicalClientDir = Resolve-PhysicalClientDir
    Write-Step "构建前端（物理目录：$physicalClientDir）..."

    Push-Location -LiteralPath $physicalClientDir
    try {
        & npx.cmd tsc -b
        if ($LASTEXITCODE -ne 0) {
            throw "前端 TypeScript 构建失败（退出码 $LASTEXITCODE）"
        }
        & npx.cmd vite build
        if ($LASTEXITCODE -ne 0) {
            throw "前端 Vite 构建失败（退出码 $LASTEXITCODE）"
        }
    } finally {
        Pop-Location
    }

    $distDir = Join-Path $physicalClientDir 'dist'
    if (-not (Test-Path -LiteralPath (Join-Path $distDir 'index.html') -PathType Leaf)) {
        throw "前端构建产物缺少 index.html：$distDir"
    }

    New-Item -ItemType Directory -Path $ResourcesDir -Force | Out-Null
    if (Test-Path -LiteralPath $ClientDestination) {
        Remove-Item -LiteralPath $ClientDestination -Recurse -Force
    }
    New-Item -ItemType Directory -Path $ClientDestination -Force | Out-Null
    Get-ChildItem -LiteralPath $distDir -Force | ForEach-Object {
        Copy-Item -LiteralPath $_.FullName -Destination $ClientDestination -Recurse -Force
    }
    Write-Step "前端静态产物已复制：$ClientDestination"
}

if (-not $SkipJlink) {
    if (-not (Test-Path -LiteralPath $AppJar -PathType Leaf)) {
        throw "缺少后端 JAR：$AppJar。请先构建后端，或移除 -SkipJlink。"
    }

    Write-Step '分析后端模块依赖（jdeps）并生成精简 JRE（jlink）...'
    $extractDir = Join-Path ([System.IO.Path]::GetTempPath()) ('sujistudy-desktop-jar-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $extractDir -Force | Out-Null

    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        [System.IO.Compression.ZipFile]::ExtractToDirectory($AppJar, $extractDir)

        $bootInfDir = Join-Path $extractDir 'BOOT-INF'
        $classesDir = Join-Path $bootInfDir 'classes'
        $libDir = Join-Path $bootInfDir 'lib'
        if (-not (Test-Path -LiteralPath $classesDir -PathType Container)) {
            throw "解包后的 app.jar 缺少 BOOT-INF/classes：$AppJar"
        }
        if (-not (Test-Path -LiteralPath $libDir -PathType Container)) {
            throw "解包后的 app.jar 缺少 BOOT-INF/lib：$AppJar"
        }

        $jdepsOutput = & $jdepsExe '--ignore-missing-deps' '--recursive' '--multi-release' '17' '--print-module-deps' '--class-path' "$libDir\*" $classesDir
        if ($LASTEXITCODE -ne 0) {
            throw "jdeps 分析失败（退出码 $LASTEXITCODE）"
        }

        $detectedModules = New-Object System.Collections.Generic.HashSet[string]
        foreach ($token in (($jdepsOutput | Out-String) -split '[,\s]+')) {
            $trimmedToken = $token.Trim()
            if ($trimmedToken -match '^(java|jdk)\.[A-Za-z0-9_.]+$') {
                [void]$detectedModules.Add($trimmedToken)
            }
        }

        $requiredModules = @(
            'java.base',
            'java.desktop',
            'java.instrument',
            'java.logging',
            'java.management',
            'java.naming',
            'java.net.http',
            'java.prefs',
            'java.rmi',
            'java.scripting',
            'java.security.jgss',
            'java.security.sasl',
            'java.sql',
            'java.transaction.xa',
            'java.xml',
            'jdk.crypto.ec',
            'jdk.unsupported',
            'jdk.zipfs'
        )

        $mergedModules = New-Object System.Collections.Generic.HashSet[string]
        foreach ($moduleName in $requiredModules) {
            [void]$mergedModules.Add($moduleName)
        }
        foreach ($moduleName in $detectedModules) {
            [void]$mergedModules.Add($moduleName)
        }
        $modulesCsv = (@($mergedModules | Sort-Object) -join ',')
        Write-Step "jlink 模块：$modulesCsv"

        if (Test-Path -LiteralPath $JreOutput) {
            Remove-Item -LiteralPath $JreOutput -Recurse -Force
        }
        $jmodsDir = Join-Path $jdkHome 'jmods'
        & $jlinkExe '--module-path' $jmodsDir '--add-modules' $modulesCsv '--strip-debug' '--no-man-pages' '--no-header-files' '--compress=2' '--output' $JreOutput
        if ($LASTEXITCODE -ne 0) {
            throw "jlink 生成精简 JRE 失败（退出码 $LASTEXITCODE）"
        }
    } finally {
        if (Test-Path -LiteralPath $extractDir) {
            Remove-Item -LiteralPath $extractDir -Recurse -Force -ErrorAction SilentlyContinue
        }
    }

    $jreJava = Join-Path (Join-Path $JreOutput 'bin') 'java.exe'
    if (-not (Test-Path -LiteralPath $jreJava -PathType Leaf)) {
        throw "精简 JRE 缺少 java.exe：$jreJava"
    }
    $jreSizeBytes = (Get-ChildItem -LiteralPath $JreOutput -Recurse -File -Force | Measure-Object -Property Length -Sum).Sum
    $jreSizeMb = [math]::Round(($jreSizeBytes / 1MB), 1)
    Write-Step ("精简 JRE 大小：{0:N1} MB" -f $jreSizeMb)

    & $jreJava '-version'
    if ($LASTEXITCODE -ne 0) {
        throw "精简 JRE 验证失败（退出码 $LASTEXITCODE）"
    }
    Write-Step '精简 JRE 验证通过。'
}

if (-not $SkipElectron) {
    $electronBuilder = Join-Path $DesktopDir 'node_modules\.bin\electron-builder.cmd'
    if (-not (Test-Path -LiteralPath $electronBuilder -PathType Leaf)) {
        throw "未找到 electron-builder：$electronBuilder。请先在 desktop 目录执行 npm install。"
    }

    Write-Step '使用 electron-builder 构建 Windows NSIS 安装包...'
    Push-Location -LiteralPath $DesktopDir
    try {
        & $electronBuilder '--win' 'nsis' '--x64'
        if ($LASTEXITCODE -ne 0) {
            throw "electron-builder 打包失败（退出码 $LASTEXITCODE）"
        }
    } finally {
        Pop-Location
    }
}

$pruneScript = Join-Path $ScriptDir 'prune-releases.ps1'
if (Test-Path -LiteralPath $pruneScript -PathType Leaf) {
    & $pruneScript
}

Write-Step '桌面端打包流程完成。'
