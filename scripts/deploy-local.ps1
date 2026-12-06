<#
速吉学习（sujistudy）一键本地部署脚本（Windows / PowerShell 5.1 兼容）

用法：
  powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1             启动中间件、后端与前端
  powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -Stop       只停后端与前端，不动中间件
  powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -Clean      停前后端 + docker compose down（数据卷保留）
  powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -WithMysql  宿主没有 MySQL 时用 Docker 起 mysql:8.0（占用 3306）

语法约定（PowerShell 5.1 兼容）：不使用 &&、||、?? 与三元运算，全部用 if/else 表达。
约束：脚本不打印任何密码、密钥与 token，只引用 server\.env 与 infra\.env 的键名。

后端读取环境变量的机制：application.yml 的 spring.config.import 使用 optional:file:./server/.env[.properties]
与 optional:file:./.env[.properties]，路径相对进程工作目录。因此本脚本把后端的 WorkingDirectory
固定为仓库根目录，读到的正是 server\.env。
#>

param(
    [switch]$Stop,
    [switch]$Clean,
    [switch]$WithMysql,
    [switch]$Help
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

# 兼容 bash 风格的参数：--stop / --clean / --with-mysql / --help
foreach ($item in $args) {
    switch -Regex ($item) {
        '^(--stop|-s)$' { $Stop = $true }
        '^(--clean|-c)$' { $Clean = $true }
        '^(--with-mysql)$' { $WithMysql = $true }
        '^(--help|-h|/\?)$' { $Help = $true }
        default {
            Write-Host "[失败] 未知参数：$item（用 -Help 查看用法）" -ForegroundColor Red
            exit 1
        }
    }
}

# ---------------------------------------------------------------------------
# 路径与常量
# ---------------------------------------------------------------------------

$script:RootDir = Split-Path -Parent $PSScriptRoot
$script:ComposeFile = Join-Path $script:RootDir 'infra\docker-compose.yml'
$script:InfraEnv = Join-Path $script:RootDir 'infra\.env'
$script:ServerEnv = Join-Path $script:RootDir 'server\.env'
$script:ServerDir = Join-Path $script:RootDir 'server'
$script:ClientDir = Join-Path $script:RootDir 'client'
$script:JarPath = Join-Path $script:ServerDir 'target\sujistudy-server-0.0.1-SNAPSHOT.jar'
$script:LogDir = Join-Path $script:RootDir 'logs'
$script:BackendLog = Join-Path $script:LogDir 'backend.log'
$script:BackendErrLog = Join-Path $script:LogDir 'backend.err.log'
$script:BackendPidFile = Join-Path $script:LogDir 'backend.pid'
$script:FrontendLog = Join-Path $script:LogDir 'frontend.log'
$script:FrontendErrLog = Join-Path $script:LogDir 'frontend.err.log'
$script:FrontendPidFile = Join-Path $script:LogDir 'frontend.pid'

$script:BackendPort = 8080
$script:FrontendPort = 5173
$script:HealthTimeoutSeconds = 120
$script:BackendTimeoutSeconds = 180
$script:FrontendTimeoutSeconds = 120

$script:MysqlContainerName = 'sujistudy-mysql-local'
$script:MysqlVolumeName = 'sujistudy-mysql-local-data'

$script:BackendMarkers = @('sujistudy-server')
$script:FrontendMarkers = @('vite', 'npm run dev', 'npm-cli.js')

$script:ComposeHasMysql = $false
$script:MysqlUnmet = $false
$script:BackendManaged = $false
$script:FrontendManaged = $false
$script:UnmetRequirements = New-Object System.Collections.ArrayList
$script:EnvValues = @{}

# 端点默认值，由 Resolve-Endpoints 覆盖
$script:DbHost = '127.0.0.1'
$script:DbPort = 3306
$script:DbName = 'sujistudy'
$script:DbUser = 'sujistudy'
$script:RedisHost = '127.0.0.1'
$script:RedisPort = 6379
$script:RabbitHost = '127.0.0.1'
$script:RabbitPort = 5672
$script:MinioHost = '127.0.0.1'
$script:MinioPort = 9000
$script:QdrantHost = '127.0.0.1'
$script:QdrantPort = 6333

# ---------------------------------------------------------------------------
# 输出
# ---------------------------------------------------------------------------

function Write-Info {
    param([string]$Message)
    Write-Host "[信息] $Message" -ForegroundColor Cyan
}

function Write-Ok {
    param([string]$Message)
    Write-Host "[完成] $Message" -ForegroundColor Green
}

function Write-Warn {
    param([string]$Message)
    Write-Host "[注意] $Message" -ForegroundColor Yellow
}

function Write-Err {
    param([string]$Message)
    Write-Host "[失败] $Message" -ForegroundColor Red
}

function Write-Section {
    param([string]$Title)
    Write-Host ''
    Write-Host "== $Title ==" -ForegroundColor White
}

function Show-Usage {
    Write-Host @'
速吉学习一键本地部署（Windows）

用法：
  powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 [-Stop | -Clean] [-WithMysql]

选项：
  -Help, --help        显示本帮助
  -Stop,  --stop       只停后端与前端进程，不动中间件容器
  -Clean, --clean      停后端与前端，再执行 docker compose down（数据卷保留）
  -WithMysql           宿主没有 MySQL 时，用 Docker 起 mysql:8.0 并建库建账号
                       该容器占用 3306，本机已有原生 MySQL 时不要使用

脚本顺序：
  1. 检查 docker、docker compose v2、java 17+、node 18+、npm
  2. 缺少 infra\.env 或 server\.env 时调用 scripts\init-env.ps1 生成随机密钥
  3. 启动 infra\docker-compose.yml 里的 redis、rabbitmq、minio、qdrant
  4. 轮询 MySQL 3306、Redis 6379、RabbitMQ 5672、MinIO 9000、Qdrant 6333（最多 120 秒）
  5. 建业务库、按源码新旧决定是否打包后端 jar
  6. 后台启动后端与 Vite，日志与 PID 写入 logs\
  7. 打印访问地址与管理员密码来源（不打印密码本身）

重复执行是安全的：进程已在运行就跳过启动，不会重复拉起。
'@
}

# ---------------------------------------------------------------------------
# 原生命令调用：统一在 Continue 模式下收集 stdout/stderr 与退出码
# 直接写 2>&1 在 ErrorActionPreference=Stop 下可能被当成终止性错误，故集中封装。
# ---------------------------------------------------------------------------

function Invoke-NativeCapture {
    param([scriptblock]$Action)
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = (& $Action 2>&1 | ForEach-Object { $_.ToString() }) -join "`n"
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    return (New-Object PSObject -Property @{ Output = $output; ExitCode = $exitCode })
}

function Invoke-NativePassthrough {
    param([scriptblock]$Action)
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $Action 2>&1 | ForEach-Object { Write-Host $_.ToString() }
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    return $exitCode
}

# ---------------------------------------------------------------------------
# 通用工具
# ---------------------------------------------------------------------------

function Test-TcpPort {
    param(
        [string]$TargetHost,
        [int]$Port,
        [int]$TimeoutMs = 1500
    )
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $asyncResult = $client.BeginConnect($TargetHost, $Port, $null, $null)
        if (-not $asyncResult.AsyncWaitHandle.WaitOne($TimeoutMs, $false)) {
            return $false
        }
        $client.EndConnect($asyncResult)
        return $true
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Test-PortListening {
    param([int]$Port)
    $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    if ($null -eq $conn) {
        return $false
    }
    return $true
}

function Get-PortOwnerPid {
    param([int]$Port)
    $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($null -eq $conn) {
        return 0
    }
    return [int]$conn.OwningProcess
}

function Test-HttpOk {
    param([string]$Url)
    try {
        $response = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 4 -ErrorAction Stop
        return ($response.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Read-PidFile {
    param([string]$Path)
    if (-not (Test-Path $Path)) {
        return 0
    }
    $raw = Get-Content -Path $Path -Raw -ErrorAction SilentlyContinue
    if ($null -eq $raw) {
        return 0
    }
    $digits = $raw -replace '[^0-9]', ''
    if ($digits.Length -eq 0) {
        return 0
    }
    return [int]$digits
}

function Test-ProcessAlive {
    param([int]$ProcessId)
    if ($ProcessId -le 0) {
        return $false
    }
    $proc = Get-Process -Id $ProcessId -ErrorAction SilentlyContinue
    if ($null -eq $proc) {
        return $false
    }
    return $true
}

function Get-ProcessCommandLine {
    param([int]$ProcessId)
    try {
        $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$ProcessId" -ErrorAction Stop
        if ($null -eq $proc) {
            return ''
        }
        if ($null -eq $proc.CommandLine) {
            return ''
        }
        return [string]$proc.CommandLine
    } catch {
        return ''
    }
}

function Test-CommandLineMarker {
    param(
        [int]$ProcessId,
        [string[]]$Markers
    )
    $cmdLine = Get-ProcessCommandLine -ProcessId $ProcessId
    if ($cmdLine.Length -eq 0) {
        return $false
    }
    $lower = $cmdLine.ToLowerInvariant()
    foreach ($marker in $Markers) {
        if ($lower.Contains($marker.ToLowerInvariant())) {
            return $true
        }
    }
    return $false
}

function Stop-ProcessTree {
    param([int]$ProcessId)
    # /T 连子进程一起结束：npm 与 vite 是父子关系，只杀父进程会留下孤儿子进程
    $target = $ProcessId
    Invoke-NativeCapture -Action { taskkill /PID $target /T /F } | Out-Null
}

function ConvertTo-MajorVersion {
    param([string]$Raw)
    if ([string]::IsNullOrWhiteSpace($Raw)) {
        return 0
    }
    $value = $Raw.Trim()
    $value = $value -replace '^v', ''
    if ($value -match '^1\.(\d+)') {
        return [int]$Matches[1]
    }
    if ($value -match '^(\d+)') {
        return [int]$Matches[1]
    }
    return 0
}

function Rotate-LogFile {
    param([string]$Path)
    # Start-Process 的重定向只能覆盖写，保留上一轮日志便于对照排查
    if (-not (Test-Path $Path)) {
        return
    }
    $info = Get-Item -Path $Path
    if ($info.Length -eq 0) {
        return
    }
    $previous = "$Path.prev"
    if (Test-Path $previous) {
        Remove-Item -Path $previous -Force -ErrorAction SilentlyContinue
    }
    Move-Item -Path $Path -Destination $previous -Force -ErrorAction SilentlyContinue
}

function Show-LogTail {
    param([string]$Path)
    if (-not (Test-Path $Path)) {
        return
    }
    $tail = Get-Content -Path $Path -Tail 40 -ErrorAction SilentlyContinue
    if ($null -eq $tail) {
        return
    }
    foreach ($line in $tail) {
        Write-Host $line
    }
}

# ---------------------------------------------------------------------------
# Compose 封装
# ---------------------------------------------------------------------------

function Invoke-Compose {
    param([string[]]$ComposeArgs)
    $composeParts = @('compose', '--env-file', $script:InfraEnv, '-f', $script:ComposeFile) + $ComposeArgs
    $result = Invoke-NativePassthrough -Action { & docker $composeParts }
    return $result
}

function Get-ComposeServices {
    $composeParts = @('compose', '--env-file', $script:InfraEnv, '-f', $script:ComposeFile, 'config', '--services')
    $result = Invoke-NativeCapture -Action { & docker $composeParts }
    return $result.Output
}

# ---------------------------------------------------------------------------
# 环境变量读取（只取键值，不打印）
# ---------------------------------------------------------------------------

function Import-EnvFile {
    param([string]$Path)
    if (-not (Test-Path $Path)) {
        return
    }
    $lines = Get-Content -Path $Path -Encoding UTF8 -ErrorAction SilentlyContinue
    foreach ($line in $lines) {
        $text = $line.TrimEnd()
        if ($text.Length -eq 0) {
            continue
        }
        if ($text.StartsWith('#')) {
            continue
        }
        $text = $text -replace '^export\s+', ''
        if ($text -match '^([A-Za-z_][A-Za-z0-9_]*)=(.*)$') {
            $key = $Matches[1]
            $value = $Matches[2]
            if ($value -match '^"(.*)"$') {
                $value = $Matches[1]
            } elseif ($value -match "^'(.*)'$") {
                $value = $Matches[1]
            }
            if (-not $script:EnvValues.ContainsKey($key)) {
                $script:EnvValues[$key] = $value
            }
            # 已在进程环境里显式设置的值优先；SetEnvironmentVariable 收到空串会删除变量，故只写非空值
            $existing = [System.Environment]::GetEnvironmentVariable($key)
            if ([string]::IsNullOrEmpty($existing) -and $value.Length -gt 0) {
                [System.Environment]::SetEnvironmentVariable($key, $value)
            }
        }
    }
}

function Get-EnvValue {
    param(
        [string]$Key,
        [string]$Default
    )
    if ($script:EnvValues.ContainsKey($Key)) {
        $value = [string]$script:EnvValues[$Key]
        if ($value.Length -gt 0) {
            return $value
        }
    }
    if ($Default.Length -gt 0) {
        return $Default
    }
    return ''
}

# ---------------------------------------------------------------------------
# 解析端点
# ---------------------------------------------------------------------------

function Split-Endpoint {
    param(
        [string]$Url,
        [string]$DefaultHost,
        [int]$DefaultPort
    )
    $result = New-Object PSObject -Property @{ Host = $DefaultHost; Port = $DefaultPort }
    if ([string]::IsNullOrWhiteSpace($Url)) {
        return $result
    }
    $rest = $Url
    $schemeIndex = $rest.IndexOf('://')
    if ($schemeIndex -ge 0) {
        $rest = $rest.Substring($schemeIndex + 3)
    }
    $slashIndex = $rest.IndexOf('/')
    if ($slashIndex -ge 0) {
        $rest = $rest.Substring(0, $slashIndex)
    }
    $colonIndex = $rest.IndexOf(':')
    if ($colonIndex -ge 0) {
        $result.Host = $rest.Substring(0, $colonIndex)
        $portText = $rest.Substring($colonIndex + 1)
        $portNumber = 0
        if ([int]::TryParse($portText, [ref]$portNumber)) {
            $result.Port = $portNumber
        }
    } elseif ($rest.Length -gt 0) {
        $result.Host = $rest
    }
    if ([string]::IsNullOrEmpty($result.Host)) {
        $result.Host = $DefaultHost
    }
    return $result
}

function Resolve-Endpoints {
    $dbUrl = Get-EnvValue -Key 'SUJISTUDY_DB_URL' -Default ''
    $db = Split-Endpoint -Url $dbUrl -DefaultHost '127.0.0.1' -DefaultPort 3306
    $script:DbHost = $db.Host
    $script:DbPort = $db.Port

    $name = ''
    if ($dbUrl -match '^jdbc:mysql://[^/]+/([^?]+)') {
        $name = $Matches[1]
    }
    if ($name.Length -eq 0) {
        $name = 'sujistudy'
    }
    if ($name -notmatch '^[A-Za-z0-9_]+$') {
        Write-Warn "数据库名 $name 含特殊字符，跳过自动建库，请手工创建。"
        $name = ''
    }
    $script:DbName = $name

    $script:DbUser = Get-EnvValue -Key 'SUJISTUDY_DB_USER' -Default 'sujistudy'

    $script:RedisHost = Get-EnvValue -Key 'SUJISTUDY_REDIS_HOST' -Default '127.0.0.1'
    $redisPortValue = Get-EnvValue -Key 'SUJISTUDY_REDIS_PORT' -Default '6379'
    $parsedPort = 0
    if ([int]::TryParse($redisPortValue, [ref]$parsedPort)) { $script:RedisPort = $parsedPort }

    $script:RabbitHost = Get-EnvValue -Key 'SUJISTUDY_RABBITMQ_HOST' -Default '127.0.0.1'
    $rabbitPortValue = Get-EnvValue -Key 'SUJISTUDY_RABBITMQ_PORT' -Default '5672'
    $parsedPort = 0
    if ([int]::TryParse($rabbitPortValue, [ref]$parsedPort)) { $script:RabbitPort = $parsedPort }

    $minioDefault = 'http://127.0.0.1:9000'
    $minioUrl = Get-EnvValue -Key 'SUJISTUDY_MINIO_ENDPOINT' -Default $minioDefault
    $minio = Split-Endpoint -Url $minioUrl -DefaultHost '127.0.0.1' -DefaultPort 9000
    $script:MinioHost = $minio.Host
    $script:MinioPort = $minio.Port

    $qdrantDefault = 'http://127.0.0.1:6333'
    $qdrantUrl = Get-EnvValue -Key 'SUJISTUDY_QDRANT_URL' -Default $qdrantDefault
    $qdrant = Split-Endpoint -Url $qdrantUrl -DefaultHost '127.0.0.1' -DefaultPort 6333
    $script:QdrantHost = $qdrant.Host
    $script:QdrantPort = $qdrant.Port
}

# ---------------------------------------------------------------------------
# 前置依赖
# ---------------------------------------------------------------------------

function Get-InstallHint {
    param([string]$Tool)
    switch ($Tool) {
        'docker' {
            return '安装 Docker Desktop（winget install Docker.DockerDesktop），启用 WSL 2 后端并确认 daemon 正在运行'
        }
        'compose' {
            return 'Docker Desktop 自带 compose v2 插件；独立安装用 winget install Docker.DockerCompose'
        }
        'java' {
            return '安装 JDK 17 或更新版本（winget install EclipseAdoptium.Temurin.17.JDK），并设置 JAVA_HOME'
        }
        'node' {
            return '安装 Node.js 18 LTS 或更新版本（winget install OpenJS.NodeJS.LTS）'
        }
        'npm' {
            return 'npm 随 Node.js 一起安装，先确认 PATH 里有 Node.js 的 bin 目录'
        }
        'mysql' {
            return '安装 MySQL 8（winget install Oracle.MySQL）并启动服务，或用 -WithMysql 让 Docker 起一个'
        }
        default {
            return "按官方文档安装 $Tool"
        }
    }
}

function Test-Dependencies {
    Write-Section '检查前置依赖'

    $missing = New-Object System.Collections.ArrayList
    foreach ($tool in @('docker', 'java', 'node', 'npm')) {
        $command = Get-Command $tool -ErrorAction SilentlyContinue
        if ($null -eq $command) {
            [void]$missing.Add($tool)
        }
    }

    if ($missing.Count -gt 0) {
        Write-Err "缺少以下命令：$($missing -join '、')"
        foreach ($tool in $missing) {
            Write-Err "  ${tool}：$(Get-InstallHint -Tool $tool)"
        }
        return $false
    }

    $dockerInfo = Invoke-NativeCapture -Action { docker info }
    if ($dockerInfo.ExitCode -ne 0) {
        Write-Err 'Docker 守护进程未运行。'
        Write-Err "安装方式：$(Get-InstallHint -Tool 'docker')"
        Write-Err '启动方式：打开 Docker Desktop，等待状态变为 Running 后重跑本脚本。'
        return $false
    }

    $composeInfo = Invoke-NativeCapture -Action { docker compose version }
    if ($composeInfo.ExitCode -ne 0) {
        Write-Err '缺少 docker compose v2 子命令（本脚本不使用旧的 docker-compose 命令）。'
        Write-Err "安装方式：$(Get-InstallHint -Tool 'compose')"
        return $false
    }

    $javaInfo = Invoke-NativeCapture -Action { java -version }
    $javaText = $javaInfo.Output
    $javaMajor = 0
    if ($javaText -match 'version "([^"]+)"') {
        $javaMajor = ConvertTo-MajorVersion -Raw $Matches[1]
    }
    if ($javaMajor -lt 17) {
        Write-Err "Java 主版本为 $javaMajor，需要 17 或更高。"
        Write-Err "安装方式：$(Get-InstallHint -Tool 'java')"
        Write-Err "java -version 输出：$javaText"
        return $false
    }

    $nodeInfo = Invoke-NativeCapture -Action { node -v }
    $nodeText = $nodeInfo.Output.Trim()
    $nodeMajor = ConvertTo-MajorVersion -Raw $nodeText
    if ($nodeMajor -lt 18) {
        Write-Err "Node.js 主版本为 $nodeMajor，需要 18 或更高。"
        Write-Err "安装方式：$(Get-InstallHint -Tool 'node')"
        return $false
    }

    $dockerVersion = (Invoke-NativeCapture -Action { docker --version }).Output.Trim()
    Write-Ok "docker 可用：$dockerVersion，compose v2 可用"
    Write-Ok "java $javaMajor，node $nodeText"
    return $true
}

# ---------------------------------------------------------------------------
# 环境变量文件
# ---------------------------------------------------------------------------

function Test-EnvFiles {
    Write-Section '准备环境变量文件'
    if ((Test-Path $script:InfraEnv) -and (Test-Path $script:ServerEnv)) {
        Write-Ok 'infra\.env 与 server\.env 已存在，保留现有内容'
        return $true
    }
    $initScript = Join-Path $PSScriptRoot 'init-env.ps1'
    if (-not (Test-Path $initScript)) {
        Write-Err '找不到 scripts\init-env.ps1，无法生成 .env'
        return $false
    }
    Write-Info '调用 scripts\init-env.ps1 生成随机密码与密钥'
    $result = Invoke-NativePassthrough -Action { & powershell -NoProfile -ExecutionPolicy Bypass -File $initScript }
    if ($result -ne 0) {
        Write-Err 'scripts\init-env.ps1 执行失败'
        return $false
    }
    if ((Test-Path $script:InfraEnv) -and (Test-Path $script:ServerEnv)) {
        Write-Ok '已生成 infra\.env 与 server\.env'
        return $true
    }
    Write-Err 'scripts\init-env.ps1 执行后 .env 仍不完整'
    return $false
}

# ---------------------------------------------------------------------------
# 中间件
# ---------------------------------------------------------------------------

function Start-OptionalMysqlContainer {
    if (-not $WithMysql) {
        return $true
    }
    Write-Section '启动可选 MySQL 容器（-WithMysql）'

    $dbHost = $script:DbHost
    if (-not ($dbHost -eq 'localhost' -or $dbHost -eq '127.0.0.1' -or $dbHost -eq '::1')) {
        Write-Warn "SUJISTUDY_DB_URL 指向远程主机 $dbHost，-WithMysql 只用于本机，已跳过。"
        return $true
    }

    if (Test-TcpPort -TargetHost $script:DbHost -Port $script:DbPort) {
        Write-Warn "$($script:DbHost):$($script:DbPort) 已被占用，跳过 Docker MySQL；脚本会直接复用现有数据库。"
        return $true
    }

    $exists = (Invoke-NativeCapture -Action { docker ps -a --filter "name=^$($script:MysqlContainerName)$" --format '{{.Names}}' }).Output
    if ($exists -match [regex]::Escape($script:MysqlContainerName)) {
        Write-Info "容器 $($script:MysqlContainerName) 已存在，直接启动"
        $startResult = Invoke-NativeCapture -Action { docker start $script:MysqlContainerName }
        if ($startResult.ExitCode -eq 0) {
            Write-Ok "已启动 $($script:MysqlContainerName)"
            return $true
        }
        Write-Err "启动容器 $($script:MysqlContainerName) 失败"
        return $false
    }

    # 口令通过临时 env 文件注入，不出现在 docker run 命令行里；先把值收成本地变量，避免闭包取不到
    $tempEnv = Join-Path $env:TEMP ('sujistudy-mysql-' + [guid]::NewGuid().ToString('N') + '.env')
    $dbPassword = Get-EnvValue -Key 'SUJISTUDY_DB_PASSWORD' -Default ''
    $databaseName = $script:DbName
    $databaseUser = $script:DbUser
    $lines = @(
        "MYSQL_ROOT_PASSWORD=$dbPassword",
        "MYSQL_DATABASE=$databaseName",
        "MYSQL_USER=$databaseUser",
        "MYSQL_PASSWORD=$dbPassword"
    )
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($tempEnv, $lines, $utf8NoBom)

    $containerName = $script:MysqlContainerName
    $volumeSpec = "$($script:MysqlVolumeName):/var/lib/mysql"
    $portSpec = "127.0.0.1:$($script:DbPort):3306"
    $runResult = Invoke-NativeCapture -Action {
        docker run -d `
            --name $containerName `
            --restart unless-stopped `
            -p $portSpec `
            --env-file $tempEnv `
            -v $volumeSpec `
            mysql:8.0 `
            --character-set-server=utf8mb4 `
            --collation-server=utf8mb4_unicode_ci
    }
    Remove-Item -Path $tempEnv -Force -ErrorAction SilentlyContinue

    if ($runResult.ExitCode -ne 0) {
        Write-Err 'Docker MySQL 启动失败，请检查镜像拉取与 3306 占用。'
        Write-Err "docker run 输出：$($runResult.Output)"
        return $false
    }
    Write-Ok "已启动 $containerName，数据卷 $($script:MysqlVolumeName) 保留"
    return $true
}

function Start-Middleware {
    Write-Section '启动中间件'
    if (-not (Test-Path $script:ComposeFile)) {
        Write-Err "找不到 $($script:ComposeFile)"
        return $false
    }

    $services = Get-ComposeServices
    if ($services -match '(^|\n)\s*mysql\s*(\r?\n|$)') {
        $script:ComposeHasMysql = $true
        Write-Info 'infra\docker-compose.yml 含 mysql 服务，MySQL 按容器等待'
    } else {
        $script:ComposeHasMysql = $false
        Write-Info 'infra\docker-compose.yml 不含 mysql 服务，MySQL 按宿主服务检测'
    }

    Write-Info 'docker compose up -d（redis、rabbitmq、minio、qdrant）'
    $exitCode = Invoke-Compose -ComposeArgs @('up', '-d')
    if ($exitCode -eq 0) {
        Write-Ok '中间件容器已提交启动'
    } else {
        # 同名容器若由 compose 之外的方式创建（例如手工 docker run），compose 无法接管，
        # 会因名称冲突报错。四个端口都已就绪时继续，避免阻断后续步骤。
        Write-Warn 'docker compose up -d 返回非零退出码，先检查四个端口是否已就绪。'
        $allReady = $true
        foreach ($port in @($script:RedisPort, $script:RabbitPort, $script:MinioPort, $script:QdrantPort)) {
            if (-not (Test-TcpPort -TargetHost '127.0.0.1' -Port $port)) {
                $allReady = $false
            }
        }
        if (-not $allReady) {
            Write-Err 'docker compose up -d 失败且中间件端口未全部就绪，请检查 Docker Desktop 状态与镜像拉取。'
            Write-Err '排查：docker compose --env-file infra\.env -f infra\docker-compose.yml ps'
            return $false
        }
        Write-Warn 'Redis、RabbitMQ、MinIO、Qdrant 端口均在监听，继续部署。'
        Write-Warn '常见原因：同名容器由本 compose 之外的方式创建（例如手工 docker run），compose 无法接管。'
        Write-Warn '如需由 compose 统一管理，先自行删除外部通同名容器，再重跑本脚本。'
    }

    if (-not (Start-OptionalMysqlContainer)) {
        return $false
    }
    return $true
}

function Wait-Middleware {
    Write-Section "等待中间件就绪（最多 $($script:HealthTimeoutSeconds) 秒）"

    $names = @('MySQL', 'Redis', 'RabbitMQ', 'MinIO', 'Qdrant')
    $hosts = @($script:DbHost, $script:RedisHost, $script:RabbitHost, $script:MinioHost, $script:QdrantHost)
    $ports = @($script:DbPort, $script:RedisPort, $script:RabbitPort, $script:MinioPort, $script:QdrantPort)
    $ready = @($false, $false, $false, $false, $false)
    $deadline = (Get-Date).AddSeconds($script:HealthTimeoutSeconds)

    while ($true) {
        $pending = 0
        for ($i = 0; $i -lt $names.Count; $i++) {
            if (-not $ready[$i]) {
                if (Test-TcpPort -TargetHost $hosts[$i] -Port $ports[$i]) {
                    $ready[$i] = $true
                } else {
                    $pending = $pending + 1
                }
            }
        }
        if ($pending -eq 0) {
            break
        }
        if ((Get-Date) -ge $deadline) {
            break
        }
        Start-Sleep -Seconds 2
    }

    $hardFailure = $false
    for ($i = 0; $i -lt $names.Count; $i++) {
        if ($ready[$i]) {
            Write-Ok "$($names[$i]) 已监听 $($hosts[$i]):$($ports[$i])"
        } elseif ($i -eq 0 -and (-not $script:ComposeHasMysql)) {
            $script:MysqlUnmet = $true
            Write-Warn "MySQL 未监听 $($hosts[$i]):$($ports[$i])，记为需要手动准备"
        } elseif ($i -eq 0) {
            $hardFailure = $true
            Write-Err "MySQL 容器在 $($script:HealthTimeoutSeconds) 秒内未监听 $($hosts[$i]):$($ports[$i])"
            Write-Err '排查：docker compose --env-file infra\.env -f infra\docker-compose.yml ps'
            Write-Err '查看日志：docker logs sujistudy-mysql'
        } else {
            $hardFailure = $true
            $containerName = 'sujistudy-' + $names[$i].ToLowerInvariant()
            Write-Err "$($names[$i]) 在 $($script:HealthTimeoutSeconds) 秒内未监听 $($hosts[$i]):$($ports[$i])"
            Write-Err '排查：docker compose --env-file infra\.env -f infra\docker-compose.yml ps'
            Write-Err "查看日志：docker logs $containerName"
        }
    }

    if ($script:MysqlUnmet) {
        Write-Warn 'infra\docker-compose.yml 没有 mysql 服务，脚本不会强行拉起数据库。'
        Write-Warn '准备方式一：安装本机 MySQL 8 并启动服务。'
        Write-Warn '准备方式二：加 -WithMysql 重跑本脚本，用 Docker 起 mysql:8.0（占用 3306）。'
        Write-Warn "安装提示：$(Get-InstallHint -Tool 'mysql')"
    }

    if ($hardFailure) {
        return $false
    }
    return $true
}

# ---------------------------------------------------------------------------
# 业务库
# ---------------------------------------------------------------------------

function Confirm-Database {
    Write-Section '准备业务库'
    if ($script:DbName.Length -eq 0) {
        Write-Warn '库名不可用，跳过自动建库'
        return $true
    }

    $createSql = "CREATE DATABASE IF NOT EXISTS $($script:DbName) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
    $dbPassword = Get-EnvValue -Key 'SUJISTUDY_DB_PASSWORD' -Default ''
    $mysqlCommand = Get-Command mysql -ErrorAction SilentlyContinue

    if ($null -ne $mysqlCommand) {
        # MYSQL_PWD 避免口令出现在命令行参数里
        $previousPassword = $env:MYSQL_PWD
        $env:MYSQL_PWD = $dbPassword
        try {
            $dbHost = $script:DbHost
            $dbPort = $script:DbPort
            $dbUser = $script:DbUser
            $createResult = Invoke-NativeCapture -Action {
                mysql -h $dbHost -P $dbPort -u $dbUser --connect-timeout=5 -e $createSql
            }
            if ($createResult.ExitCode -eq 0) {
                Write-Ok "已确认业务库 $($script:DbName) 存在"
                return $true
            }
            $useSql = "USE $($script:DbName);"
            $useResult = Invoke-NativeCapture -Action {
                mysql -h $dbHost -P $dbPort -u $dbUser --connect-timeout=5 -e $useSql
            }
            if ($useResult.ExitCode -eq 0) {
                Write-Ok "业务库 $($script:DbName) 已可访问"
                return $true
            }
        } finally {
            if ($null -eq $previousPassword) {
                Remove-Item Env:\MYSQL_PWD -ErrorAction SilentlyContinue
            } else {
                $env:MYSQL_PWD = $previousPassword
            }
        }
        Write-Warn "用 $($script:DbUser)@$($script:DbHost):$($script:DbPort) 建库或访问失败，需要管理员手工建库与授权："
        Write-Warn "  $createSql"
        Write-Warn "  GRANT ALL PRIVILEGES ON $($script:DbName).* TO '$($script:DbUser)'@'localhost';"
        return $true
    }

    Write-Warn '未找到 mysql 客户端命令，跳过自动建库。若后端启动时报库不存在，手工执行：'
    Write-Warn "  $createSql"
    return $true
}

# ---------------------------------------------------------------------------
# 后端
# ---------------------------------------------------------------------------

function Test-JarNeedsBuild {
    if (-not (Test-Path $script:JarPath)) {
        return $true
    }
    $jarTime = (Get-Item -Path $script:JarPath).LastWriteTime

    $pomPath = Join-Path $script:ServerDir 'pom.xml'
    if ((Get-Item -Path $pomPath).LastWriteTime -gt $jarTime) {
        return $true
    }

    $srcPath = Join-Path $script:ServerDir 'src'
    $newerFiles = Get-ChildItem -Path $srcPath -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -gt $jarTime } |
        Select-Object -First 1
    if ($null -ne $newerFiles) {
        return $true
    }
    return $false
}

function Build-JarIfNeeded {
    Write-Section '准备后端 jar'
    if (-not (Test-JarNeedsBuild)) {
        Write-Ok 'jar 已是最新，跳过打包'
        return $true
    }

    $mvnwCmd = Join-Path $script:ServerDir 'mvnw.cmd'
    if (-not (Test-Path $mvnwCmd)) {
        Write-Err "找不到 $mvnwCmd，无法打包后端"
        return $false
    }

    Write-Info 'jar 不存在或源码比 jar 新，执行 mvnw.cmd -q -DskipTests package'
    $serverDir = $script:ServerDir
    $buildResult = Invoke-NativePassthrough -Action {
        Push-Location $serverDir
        try {
            & $mvnwCmd -q -DskipTests package
        } finally {
            Pop-Location
        }
    }
    if ($buildResult -ne 0) {
        Write-Err '后端打包失败，请检查 Maven 网络与 JDK 配置。'
        return $false
    }
    if (-not (Test-Path $script:JarPath)) {
        Write-Err "打包完成但未找到 jar：$($script:JarPath)"
        return $false
    }
    Write-Ok '后端 jar 打包完成'
    return $true
}

function Start-Backend {
    Write-Section '启动后端'
    if (-not (Test-Path $script:LogDir)) {
        New-Item -ItemType Directory -Path $script:LogDir -Force | Out-Null
    }

    $existingPid = Read-PidFile -Path $script:BackendPidFile
    if ($existingPid -gt 0 -and (Test-ProcessAlive -ProcessId $existingPid) -and (Test-CommandLineMarker -ProcessId $existingPid -Markers $script:BackendMarkers)) {
        Write-Ok "后端已在运行（PID $existingPid），跳过启动"
        $script:BackendManaged = $true
        return $true
    }

    if (Test-PortListening -Port $script:BackendPort) {
        $owner = Get-PortOwnerPid -Port $script:BackendPort
        Write-Warn "端口 $($script:BackendPort) 已被其他进程占用（PID $owner），脚本不会结束它。"
        Write-Warn "如需由本脚本托管，请先手工停止占用 $($script:BackendPort) 的进程再重跑。"
        $script:BackendManaged = $false
        return $true
    }

    Remove-Item -Path $script:BackendPidFile -Force -ErrorAction SilentlyContinue
    Rotate-LogFile -Path $script:BackendLog
    Rotate-LogFile -Path $script:BackendErrLog

    $javaCommand = Get-Command java -ErrorAction SilentlyContinue
    if ($null -eq $javaCommand) {
        Write-Err '找不到 java 命令'
        return $false
    }

    # 工作目录固定为仓库根目录：application.yml 的 ./server/.env 才能被读到
    # jar 路径带引号，避免安装路径含空格时被拆参
    $process = Start-Process -FilePath $javaCommand.Source `
        -ArgumentList @('-jar', "`"$($script:JarPath)`"") `
        -WorkingDirectory $script:RootDir `
        -WindowStyle Hidden `
        -RedirectStandardOutput $script:BackendLog `
        -RedirectStandardError $script:BackendErrLog `
        -PassThru
    Set-Content -Path $script:BackendPidFile -Value $process.Id -Encoding ASCII
    $script:BackendManaged = $true
    Write-Ok "后端已在后台启动，日志 logs\backend.log，PID $($process.Id) 写入 logs\backend.pid"
    return $true
}

function Wait-Backend {
    Write-Section "等待后端就绪（最多 $($script:BackendTimeoutSeconds) 秒）"
    if (-not $script:BackendManaged) {
        Write-Warn "后端由外部进程占用 $($script:BackendPort)，跳过 HTTP 就绪检查"
        return $true
    }

    $deadline = (Get-Date).AddSeconds($script:BackendTimeoutSeconds)
    $pidValue = Read-PidFile -Path $script:BackendPidFile
    $url = "http://127.0.0.1:$($script:BackendPort)/api/setup/status"

    while ($true) {
        if (Test-HttpOk -Url $url) {
            Write-Ok "后端已响应 $url"
            return $true
        }
        if ($pidValue -gt 0 -and (-not (Test-ProcessAlive -ProcessId $pidValue))) {
            Write-Err '后端进程已退出，末 40 行日志：'
            Show-LogTail -Path $script:BackendLog
            Show-LogTail -Path $script:BackendErrLog
            Write-Err '常见原因：MySQL 未就绪、数据库账号无权限、8080 被占用。'
            return $false
        }
        if ((Get-Date) -ge $deadline) {
            Write-Err "后端 $($script:BackendTimeoutSeconds) 秒内未返回 200，末 40 行日志："
            Show-LogTail -Path $script:BackendLog
            Show-LogTail -Path $script:BackendErrLog
            return $false
        }
        Start-Sleep -Seconds 2
    }
}

# ---------------------------------------------------------------------------
# 前端
# ---------------------------------------------------------------------------

function Confirm-NodeModules {
    $modulesPath = Join-Path $script:ClientDir 'node_modules'
    if (Test-Path $modulesPath) {
        Write-Ok 'client\node_modules 已存在，跳过依赖安装'
        return $true
    }

    $clientDir = $script:ClientDir
    $hasLock = Test-Path (Join-Path $script:ClientDir 'package-lock.json')
    if ($hasLock) {
        Write-Info '执行 npm ci'
    } else {
        Write-Warn '缺少 package-lock.json，改用 npm install'
    }

    $installResult = Invoke-NativePassthrough -Action {
        Push-Location $clientDir
        try {
            if ($hasLock) {
                npm ci --silent
            } else {
                npm install --silent
            }
        } finally {
            Pop-Location
        }
    }
    if ($installResult -ne 0) {
        Write-Err '前端依赖安装失败，请检查 npm 网络与镜像配置。'
        return $false
    }
    Write-Ok '前端依赖安装完成'
    return $true
}

function Start-Frontend {
    Write-Section '启动前端'
    if (-not (Test-Path $script:LogDir)) {
        New-Item -ItemType Directory -Path $script:LogDir -Force | Out-Null
    }

    $existingPid = Read-PidFile -Path $script:FrontendPidFile
    if ($existingPid -gt 0 -and (Test-ProcessAlive -ProcessId $existingPid) -and (Test-CommandLineMarker -ProcessId $existingPid -Markers $script:FrontendMarkers)) {
        Write-Ok "前端已在运行（PID $existingPid），跳过启动"
        $script:FrontendManaged = $true
        return $true
    }

    if (Test-PortListening -Port $script:FrontendPort) {
        $owner = Get-PortOwnerPid -Port $script:FrontendPort
        Write-Warn "端口 $($script:FrontendPort) 已被其他进程占用（PID $owner），脚本不会结束它。"
        Write-Warn 'vite.config.ts 默认端口也是 5173，占用期间本脚本不再另起前端。'
        $script:FrontendManaged = $false
        return $true
    }

    if (-not (Confirm-NodeModules)) {
        return $false
    }

    Remove-Item -Path $script:FrontendPidFile -Force -ErrorAction SilentlyContinue
    Rotate-LogFile -Path $script:FrontendLog
    Rotate-LogFile -Path $script:FrontendErrLog

    # npm 是 .cmd 批处理，经 cmd.exe 启动最稳；停止时用 taskkill /T 结束整棵进程树
    $npmArgs = "/c npm run dev -- --port $($script:FrontendPort) --strictPort"
    $process = Start-Process -FilePath 'cmd.exe' `
        -ArgumentList $npmArgs `
        -WorkingDirectory $script:ClientDir `
        -WindowStyle Hidden `
        -RedirectStandardOutput $script:FrontendLog `
        -RedirectStandardError $script:FrontendErrLog `
        -PassThru
    Set-Content -Path $script:FrontendPidFile -Value $process.Id -Encoding ASCII
    $script:FrontendManaged = $true
    Write-Ok "前端已在后台启动，日志 logs\frontend.log，PID $($process.Id) 写入 logs\frontend.pid"
    return $true
}

function Wait-Frontend {
    Write-Section "等待前端就绪（最多 $($script:FrontendTimeoutSeconds) 秒）"
    if (-not $script:FrontendManaged) {
        Write-Warn "前端由外部进程占用 $($script:FrontendPort)，跳过 HTTP 就绪检查"
        return $true
    }

    $deadline = (Get-Date).AddSeconds($script:FrontendTimeoutSeconds)
    $pidValue = Read-PidFile -Path $script:FrontendPidFile
    $url = "http://127.0.0.1:$($script:FrontendPort)/"

    while ($true) {
        if (Test-HttpOk -Url $url) {
            Write-Ok "前端已响应 $url"
            return $true
        }
        if ($pidValue -gt 0 -and (-not (Test-ProcessAlive -ProcessId $pidValue))) {
            Write-Err '前端进程已退出，末 40 行日志：'
            Show-LogTail -Path $script:FrontendLog
            Show-LogTail -Path $script:FrontendErrLog
            return $false
        }
        if ((Get-Date) -ge $deadline) {
            Write-Err "前端 $($script:FrontendTimeoutSeconds) 秒内未返回 200，末 40 行日志："
            Show-LogTail -Path $script:FrontendLog
            Show-LogTail -Path $script:FrontendErrLog
            return $false
        }
        Start-Sleep -Seconds 2
    }
}

# ---------------------------------------------------------------------------
# 停止与清理
# ---------------------------------------------------------------------------

function Stop-SingleProcess {
    param(
        [string]$Label,
        [string]$PidFile,
        [int]$Port,
        [string[]]$Markers
    )

    $pidValue = Read-PidFile -Path $PidFile
    if ($pidValue -gt 0 -and (Test-ProcessAlive -ProcessId $pidValue)) {
        if (Test-CommandLineMarker -ProcessId $pidValue -Markers $Markers) {
            Stop-ProcessTree -ProcessId $pidValue
            Remove-Item -Path $PidFile -Force -ErrorAction SilentlyContinue
            Write-Ok "$Label 已停止（PID $pidValue）"
            return
        }
        Write-Warn "$Label 的 PID $pidValue 命令行不含预期标记，疑似 PID 复用，未结束该进程；已清理 PID 文件。"
        Remove-Item -Path $PidFile -Force -ErrorAction SilentlyContinue
        return
    }

    Remove-Item -Path $PidFile -Force -ErrorAction SilentlyContinue
    $owner = Get-PortOwnerPid -Port $Port
    if ($owner -gt 0) {
        Write-Warn "$Label 端口 $Port 仍在监听（PID $owner），但不在本脚本托管范围，未结束该进程。"
    } else {
        Write-Info "$Label 未运行"
    }
}

function Stop-App {
    Write-Section '停止后端与前端'
    Stop-SingleProcess -Label '前端' -PidFile $script:FrontendPidFile -Port $script:FrontendPort -Markers $script:FrontendMarkers
    Stop-SingleProcess -Label '后端' -PidFile $script:BackendPidFile -Port $script:BackendPort -Markers $script:BackendMarkers
}

function Stop-Everything {
    Stop-App

    Write-Section '停止中间件容器'
    $containerName = $script:MysqlContainerName
    $exists = (Invoke-NativeCapture -Action { docker ps -a --filter "name=^$containerName$" --format '{{.Names}}' }).Output
    if ($exists -match [regex]::Escape($containerName)) {
        # 只停不删：容器与数据卷都保留，补齐数据库后重跑脚本即可
        Invoke-NativePassthrough -Action { docker stop $containerName } | Out-Null
        Write-Ok "已停止可选 MySQL 容器 $containerName（容器与数据卷保留）"
    }

    if ((Test-Path $script:ComposeFile) -and (Test-Path $script:InfraEnv)) {
        # 刻意不加 -v，数据卷必须保留
        $exitCode = Invoke-Compose -ComposeArgs @('down')
        if ($exitCode -eq 0) {
            Write-Ok '中间件容器与网络已删除'
        } else {
            Write-Warn 'docker compose down 返回非零退出码，请手工检查容器状态。'
        }
    } else {
        Write-Warn '缺少 infra\docker-compose.yml 或 infra\.env，跳过 compose down'
    }

    Write-Warn "数据卷全部保留：redis-data、rabbitmq-data、minio-data、qdrant-data，以及可选的 $($script:MysqlVolumeName)。"
    Write-Warn '需要彻底清空数据时自行执行 docker volume ls 与 docker volume rm，脚本不会代劳。'
}

# ---------------------------------------------------------------------------
# 汇总
# ---------------------------------------------------------------------------

function Add-OptionalRequirements {
    $magpieUrl = Get-EnvValue -Key 'SUJISTUDY_MAGPIE_BASE_URL' -Default ''
    $magpieKey = Get-EnvValue -Key 'SUJISTUDY_MAGPIE_API_KEY' -Default ''
    if ($magpieUrl.Length -eq 0 -or $magpieKey.Length -eq 0) {
        [void]$script:UnmetRequirements.Add('模型密钥：server\.env 里 SUJISTUDY_MAGPIE_BASE_URL 与 SUJISTUDY_MAGPIE_API_KEY 为空，可在网页的模型设置里按槽位填写')
    }

    $docParser = Get-EnvValue -Key 'SUJISTUDY_DOC_PARSER' -Default 'pdfbox'
    if ($docParser -eq 'mineru' -and (-not (Test-TcpPort -TargetHost '127.0.0.1' -Port 8101))) {
        [void]$script:UnmetRequirements.Add('文档解析侧车：SUJISTUDY_DOC_PARSER=mineru 但 8101 未监听，先运行 scripts\mineru-up.ps1，或把该键改为 pdfbox')
    }

    $ffmpeg = Get-Command ffmpeg -ErrorAction SilentlyContinue
    if ($null -eq $ffmpeg) {
        [void]$script:UnmetRequirements.Add('FFmpeg：PATH 里没有 ffmpeg，视频转码与抽帧不可用，安装后重跑本脚本')
    }
}

function Show-Summary {
    Write-Section '部署结果'
    Write-Host "  前端地址        http://localhost:$($script:FrontendPort)"
    Write-Host "  后端地址        http://127.0.0.1:$($script:BackendPort)"
    Write-Host "  初始化状态接口  http://127.0.0.1:$($script:BackendPort)/api/setup/status"
    Write-Host '  RabbitMQ 管理台 http://localhost:15672'
    Write-Host '  MinIO 控制台    http://localhost:9001'
    Write-Host ''
    Write-Host '  管理员账号      root'
    Write-Host '  密码来源        server\.env 的 SUJISTUDY_ROOT_PASSWORD（本脚本不打印该值）'
    $rootPassword = Get-EnvValue -Key 'SUJISTUDY_ROOT_PASSWORD' -Default ''
    if ($rootPassword.Length -eq 0) {
        Write-Host '  该键为空时不会预建 root，首次打开网页按 SetupWizard 向导创建首位管理员。'
    }
    Write-Host ''
    Write-Host '  后端日志        logs\backend.log（上一轮日志在 logs\backend.log.prev）'
    Write-Host '  前端日志        logs\frontend.log（上一轮日志在 logs\frontend.log.prev）'
    Write-Host '  停止前后端      powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -Stop'
    Write-Host '  停止全部        powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -Clean'

    if ($script:UnmetRequirements.Count -gt 0) {
        Write-Host ''
        Write-Warn '以下前置条件尚未满足，相关功能会受限：'
        foreach ($requirement in $script:UnmetRequirements) {
            Write-Host "  - $requirement" -ForegroundColor Yellow
        }
    }
}

# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

if ($Help) {
    Show-Usage
    exit 0
}

if ($Clean) {
    Stop-Everything
    Write-Ok '已停止前后端与中间件容器，数据卷保留。'
    exit 0
}

if ($Stop) {
    Stop-App
    Write-Ok '后端与前端已停止，中间件容器保持运行。'
    exit 0
}

Write-Host '速吉学习一键本地部署（Windows）'
Write-Host "仓库：$($script:RootDir)"

if (-not (Test-Dependencies)) {
    exit 1
}

if (-not (Test-EnvFiles)) {
    exit 1
}

Import-EnvFile -Path $script:ServerEnv
Import-EnvFile -Path $script:InfraEnv
Resolve-Endpoints

if (-not (Start-Middleware)) {
    exit 1
}

if (-not (Wait-Middleware)) {
    Write-Err '中间件未在预期时间内全部就绪，部署中止。'
    exit 1
}

if ($script:MysqlUnmet) {
    [void]$script:UnmetRequirements.Add("MySQL：$($script:DbHost):$($script:DbPort) 未监听；安装本机 MySQL 8 并启动，或加 -WithMysql 重跑")
    Add-OptionalRequirements
    Write-Warn 'MySQL 不可用，后端无法启动。剩余准备动作照常执行：打包 jar 与安装前端依赖。'
    Build-JarIfNeeded | Out-Null
    Confirm-NodeModules | Out-Null
    Show-Summary
    Write-Err '补齐 MySQL 后重跑本脚本即可完成部署。'
    exit 2
}

if (-not (Confirm-Database)) {
    exit 1
}

if (-not (Build-JarIfNeeded)) {
    exit 1
}

if (-not (Start-Backend)) {
    exit 1
}

if (-not (Wait-Backend)) {
    exit 1
}

if (-not (Start-Frontend)) {
    exit 1
}

if (-not (Wait-Frontend)) {
    exit 1
}

Add-OptionalRequirements
Show-Summary
Write-Ok '本地部署完成'
