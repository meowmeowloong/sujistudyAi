#!/usr/bin/env bash
# 速吉学习（sujistudy）一键本地部署脚本（Linux / macOS）
#
# 用法：
#   bash scripts/deploy-local.sh               启动中间件、后端与前端
#   bash scripts/deploy-local.sh --stop        只停后端与前端，不动中间件
#   bash scripts/deploy-local.sh --clean       停后端与前端，再停中间件容器（数据卷保留）
#   bash scripts/deploy-local.sh --with-mysql  宿主没有 MySQL 时用 Docker 另起 mysql:8.0（占用 3306）
#
# 约束：脚本不打印任何密码、密钥与 token，只引用 server/.env 与 infra/.env 的键名。
#
# 后端读取环境变量的机制：server/src/main/resources/application.yml 的 spring.config.import 使用
# optional:file:./server/.env[.properties] 与 optional:file:./.env[.properties]，路径相对进程工作目录。
# 因此本脚本固定“在仓库根目录执行 java -jar server/target/xxx.jar”，
# 这样进程工作目录就是仓库根目录，读到的正是 server/.env。

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/infra/docker-compose.yml"
INFRA_ENV="$ROOT_DIR/infra/.env"
SERVER_ENV="$ROOT_DIR/server/.env"
JAR_PATH="$ROOT_DIR/server/target/sujistudy-server-0.0.1-SNAPSHOT.jar"
LOG_DIR="$ROOT_DIR/logs"
BACKEND_LOG="$LOG_DIR/backend.log"
BACKEND_PID_FILE="$LOG_DIR/backend.pid"
FRONTEND_LOG="$LOG_DIR/frontend.log"
FRONTEND_PID_FILE="$LOG_DIR/frontend.pid"

BACKEND_PORT=8080
FRONTEND_PORT=5173
HEALTH_TIMEOUT_SECONDS=120
BACKEND_TIMEOUT_SECONDS=180
FRONTEND_TIMEOUT_SECONDS=120

MYSQL_CONTAINER_NAME="sujistudy-mysql-local"
MYSQL_VOLUME_NAME="sujistudy-mysql-local-data"

ACTION="deploy"
WITH_MYSQL=false
MYSQL_IN_COMPOSE=false
MYSQL_UNMET=false
BACKEND_MANAGED=false
FRONTEND_MANAGED=false
UNMET_REQUIREMENTS=()

# ---------------------------------------------------------------------------
# 输出
# ---------------------------------------------------------------------------

if [ -t 1 ]; then
  C_RESET=$'\033[0m'
  C_INFO=$'\033[36m'
  C_OK=$'\033[32m'
  C_WARN=$'\033[33m'
  C_ERR=$'\033[31m'
else
  C_RESET=""
  C_INFO=""
  C_OK=""
  C_WARN=""
  C_ERR=""
fi

info() { printf '%s[信息]%s %s\n' "$C_INFO" "$C_RESET" "$*"; }
ok() { printf '%s[完成]%s %s\n' "$C_OK" "$C_RESET" "$*"; }
warn() { printf '%s[注意]%s %s\n' "$C_WARN" "$C_RESET" "$*" >&2; }
err() { printf '%s[失败]%s %s\n' "$C_ERR" "$C_RESET" "$*" >&2; }
section() { printf '\n== %s ==\n' "$*"; }

usage() {
  cat <<'EOF'
速吉学习一键本地部署（Linux / macOS）

用法：
  bash scripts/deploy-local.sh [选项]

选项：
  -h, --help       显示本帮助
      --stop       只停后端与前端进程，不动中间件容器
      --clean      停后端与前端，再执行 docker compose down（数据卷保留）
      --with-mysql 宿主没有 MySQL 时，用 Docker 起 mysql:8.0 并建库建账号
                   该容器占用 3306，本机已有原生 MySQL 时不要使用

脚本顺序：
  1. 检查 docker、docker compose v2、java 17+、node 18+、npm
  2. 缺少 infra/.env 或 server/.env 时调用 scripts/init-env.sh 生成随机密钥
  3. 启动 infra/docker-compose.yml 里的 redis、rabbitmq、minio、qdrant
  4. 轮询 MySQL 3306、Redis 6379、RabbitMQ 5672、MinIO 9000、Qdrant 6333（最多 120 秒）
  5. 建业务库、按源码新旧决定是否打包后端 jar
  6. 后台启动后端与 Vite，日志与 PID 写入 logs/
  7. 打印访问地址与管理员密码来源（不打印密码本身）

重复执行是安全的：进程已在运行就跳过启动，不会重复拉起。
EOF
}

# ---------------------------------------------------------------------------
# 通用工具
# ---------------------------------------------------------------------------

tcp_open() {
  local host="$1"
  local port="$2"
  # localhost 可能先解析到 ::1，而服务只监听 IPv4，探活时统一走 127.0.0.1
  case "$host" in
    ''|localhost|localhost.localdomain) host="127.0.0.1" ;;
  esac
  ( exec 3<>"/dev/tcp/${host}/${port}" ) >/dev/null 2>&1
}

http_ok() {
  local url="$1"
  local port="$2"
  if command -v curl >/dev/null 2>&1; then
    curl -fsS -o /dev/null --max-time 3 "$url" >/dev/null 2>&1
    return $?
  fi
  if command -v wget >/dev/null 2>&1; then
    wget -q -T 3 -O /dev/null "$url" >/dev/null 2>&1
    return $?
  fi
  # 既无 curl 也无 wget 时退化为端口探活，无法校验 HTTP 状态码
  tcp_open 127.0.0.1 "$port"
}

compose() {
  docker compose --env-file "$INFRA_ENV" -f "$COMPOSE_FILE" "$@"
}

read_pid() {
  local file="$1"
  [ -f "$file" ] || return 1
  local pid
  pid="$(tr -dc '0-9' <"$file")"
  [ -n "$pid" ] || return 1
  printf '%s' "$pid"
}

pid_running() {
  local pid="$1"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null
}

# 命令行特征命中任一标记才认作本脚本拉起的进程，避免 PID 复用时误杀无关进程
pid_matches() {
  local pid="$1"
  shift
  local cmd
  cmd="$(get_process_cmdline "$pid")"
  [ -n "$cmd" ] || return 1
  for marker in "$@"; do
    case "$cmd" in
      *"$marker"*) return 0 ;;
    esac
  done
  return 1
}

BACKEND_MARKERS=("sujistudy-server")
FRONTEND_MARKERS=("vite" "npm run dev" "npm-cli.js")

# npm 与 vite 是父子关系，只杀父进程会留下孤儿子进程
stop_pid_tree() {
  local pid="$1"
  local child
  if command -v pgrep >/dev/null 2>&1; then
    for child in $(pgrep -P "$pid" 2>/dev/null || true); do
      stop_pid_tree "$child"
    done
  fi
  kill "$pid" 2>/dev/null || true
}

# ---------------------------------------------------------------------------
# 平台识别与安装提示
# ---------------------------------------------------------------------------

detect_os() {
  case "$(uname -s 2>/dev/null || echo unknown)" in
    Darwin) printf 'macos' ;;
    Linux) printf 'linux' ;;
    MINGW*|MSYS*|CYGWIN*) printf 'windows' ;;
    *) printf 'unknown' ;;
  esac
}

OS_KIND="$(detect_os)"

install_hint() {
  local tool="$1"
  case "$tool" in
    docker)
      case "$OS_KIND" in
        macos) printf 'brew install --cask docker，或到 https://www.docker.com/products/docker-desktop 安装 Docker Desktop' ;;
        linux) printf 'curl -fsSL https://get.docker.com | sh，然后 sudo systemctl enable --now docker' ;;
        windows) printf '安装 Docker Desktop 并启用 WSL 2 后端' ;;
        *) printf '安装 Docker Engine 或 Docker Desktop' ;;
      esac
      ;;
    compose)
      case "$OS_KIND" in
        macos) printf 'Docker Desktop 自带 compose 插件；也可 brew install docker-compose' ;;
        linux) printf 'sudo apt-get install -y docker-compose-plugin（RHEL 系用 dnf install docker-compose-plugin）' ;;
        windows) printf 'Docker Desktop 自带 compose 插件' ;;
        *) printf '安装 Docker Compose v2 插件' ;;
      esac
      ;;
    java)
      case "$OS_KIND" in
        macos) printf 'brew install openjdk@17' ;;
        linux) printf 'sudo apt-get install -y openjdk-17-jdk（RHEL 系用 dnf install java-17-openjdk-devel）' ;;
        windows) printf '安装 JDK 17 或更新版本，并配置 JAVA_HOME' ;;
        *) printf '安装 JDK 17 或更新版本' ;;
      esac
      ;;
    node)
      case "$OS_KIND" in
        macos) printf 'brew install node，或用 nvm 安装 18 以上版本' ;;
        linux) printf 'curl -o- https://raw.githubusercontent.com/nvm-sh/nvm/v0.39.7/install.sh | bash，再 nvm install 18' ;;
        windows) printf '安装 Node.js 18 LTS 或更新版本' ;;
        *) printf '安装 Node.js 18 或更新版本' ;;
      esac
      ;;
    npm)
      printf 'npm 随 Node.js 一起安装，先确认 PATH 里有 Node.js 的 bin 目录'
      ;;
    mysql)
      case "$OS_KIND" in
        macos) printf 'brew install mysql@8.0 并启动服务，或加 --with-mysql 用 Docker 起一个' ;;
        linux) printf 'sudo apt-get install -y mysql-server，或加 --with-mysql 用 Docker 起一个' ;;
        windows) printf '安装 MySQL 8 并启动服务，或加 --with-mysql 用 Docker 起一个' ;;
        *) printf '安装 MySQL 8，或加 --with-mysql 用 Docker 起一个' ;;
      esac
      ;;
    *) printf '按官方文档安装 %s' "$tool" ;;
  esac
}

version_major() {
  # 从 17.0.21 / v18.19.1 / 1.8.0_402 里取主版本号；无法识别时返回 0
  local raw="$1"
  raw="${raw#v}"
  raw="${raw%%_*}"
  case "$raw" in
    1.*) raw="${raw#1.}" ;;
  esac
  raw="${raw%%.*}"
  case "$raw" in
    ''|*[!0-9]*) printf '0' ;;
    *) printf '%s' "$raw" ;;
  esac
}

# 取进程命令行文本：/proc 优先，其次 ps 的两种写法，最后是 ps -p 的整行输出。
# MSYS（Git Bash）与部分 BSD 不支持 ps -o args=，所以保留三条兜底路径。
get_process_cmdline() {
  local pid="$1"
  local out=""
  if [ -r "/proc/${pid}/cmdline" ]; then
    out="$(tr '\0' ' ' < "/proc/${pid}/cmdline" 2>/dev/null || true)"
    if [ -n "$out" ]; then
      printf '%s' "$out"
      return 0
    fi
  fi
  out="$(ps -p "$pid" -o args= 2>/dev/null || true)"
  if [ -z "$out" ]; then
    out="$(ps -p "$pid" -o command= 2>/dev/null || true)"
  fi
  if [ -z "$out" ]; then
    out="$(ps -p "$pid" 2>/dev/null | tail -n 1 || true)"
  fi
  printf '%s' "$out"
}

java_major_version() {
  local line ver
  line="$(java -version 2>&1 | head -n 1)"
  ver="$(printf '%s' "$line" | sed -n 's/.*version "\([^"]*\)".*/\1/p')"
  [ -n "$ver" ] || ver="$(printf '%s' "$line" | awk '{print $3}' | tr -d '"')"
  version_major "$ver"
}

# ---------------------------------------------------------------------------
# 前置依赖
# ---------------------------------------------------------------------------

MISSING_TOOLS=()

check_dependencies() {
  section "检查前置依赖（平台：${OS_KIND}）"

  local tool
  for tool in docker java node npm; do
    if ! command -v "$tool" >/dev/null 2>&1; then
      MISSING_TOOLS+=("$tool")
    fi
  done

  if [ ${#MISSING_TOOLS[@]} -gt 0 ]; then
    err "缺少以下命令：${MISSING_TOOLS[*]}"
    for tool in "${MISSING_TOOLS[@]}"; do
      err "  ${tool}：$(install_hint "$tool")"
    done
    return 1
  fi

  if ! docker info >/dev/null 2>&1; then
    err "Docker 守护进程未运行。"
    err "安装方式：$(install_hint docker)"
    err "启动方式：Linux 用 sudo systemctl start docker；macOS 打开 Docker Desktop 后等待其就绪。"
    return 1
  fi

  if ! docker compose version >/dev/null 2>&1; then
    err "缺少 docker compose v2 子命令（本脚本不使用旧的 docker-compose 命令）。"
    err "安装方式：$(install_hint compose)"
    return 1
  fi

  local jv nv
  jv="$(java_major_version)"
  if [ -z "$jv" ] || [ "$jv" -lt 17 ] 2>/dev/null; then
    err "Java 主版本为 ${jv:-未知}，需要 17 或更高。"
    err "安装方式：$(install_hint java)"
    return 1
  fi

  nv="$(version_major "$(node -v 2>/dev/null || echo v0)")"
  if [ -z "$nv" ] || [ "$nv" -lt 18 ] 2>/dev/null; then
    err "Node.js 主版本为 ${nv:-未知}，需要 18 或更高。"
    err "安装方式：$(install_hint node)"
    return 1
  fi

  if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
    warn "未找到 curl 与 wget，健康检查退化为端口探活，不校验 HTTP 状态码。"
  fi

  ok "docker 可用，compose v2 可用"
  ok "java ${jv}，node $(node -v)，npm 可用"
  return 0
}

# ---------------------------------------------------------------------------
# 环境变量文件
# ---------------------------------------------------------------------------

load_env_file() {
  local file="$1"
  [ -r "$file" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    case "$line" in
      ''|'#'*) continue ;;
    esac
    if [[ "$line" == export\ * ]]; then
      line="${line#export }"
    fi
    if [[ "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
      local key="${BASH_REMATCH[1]}"
      local val="${BASH_REMATCH[2]}"
      # 已在环境里显式设置的键优先，便于临时覆盖
      if declare -p "$key" >/dev/null 2>&1; then
        continue
      fi
      if [[ "$val" =~ ^\"(.*)\"$ ]]; then
        val="${BASH_REMATCH[1]}"
      elif [[ "$val" =~ ^\'(.*)\'$ ]]; then
        val="${BASH_REMATCH[1]}"
      fi
      export "$key=$val"
    fi
  done <"$file"
}

ensure_env_files() {
  section "准备环境变量文件"
  if [ -f "$INFRA_ENV" ] && [ -f "$SERVER_ENV" ]; then
    ok "infra/.env 与 server/.env 已存在，保留现有内容"
    return 0
  fi
  if [ ! -f "$ROOT_DIR/scripts/init-env.sh" ]; then
    err "找不到 scripts/init-env.sh，无法生成 .env"
    return 1
  fi
  info "调用 scripts/init-env.sh 生成随机密码与密钥"
  bash "$ROOT_DIR/scripts/init-env.sh"
  if [ ! -f "$INFRA_ENV" ] || [ ! -f "$SERVER_ENV" ]; then
    err "scripts/init-env.sh 执行后 .env 仍不完整"
    return 1
  fi
  ok "已生成 infra/.env 与 server/.env"
  return 0
}

# ---------------------------------------------------------------------------
# 端点解析（只取地址，不打印口令）
# ---------------------------------------------------------------------------

parse_endpoint() {
  # 用法：parse_endpoint <URL> <默认主机> <默认端口>，输出 "host port"
  local url="$1"
  local def_host="$2"
  local def_port="$3"
  local rest host port
  rest="${url#*://}"
  rest="${rest%%/*}"
  host="${rest%%:*}"
  if [[ "$rest" == *:* ]]; then
    port="${rest##*:}"
  else
    port="$def_port"
  fi
  [ -n "$host" ] || host="$def_host"
  case "$port" in
    ''|*[!0-9]*) port="$def_port" ;;
  esac
  printf '%s %s' "$host" "$port"
}

resolve_endpoints() {
  local parsed

  parsed="$(parse_endpoint "${SUJISTUDY_DB_URL:-}" 127.0.0.1 3306)"
  DB_HOST="${parsed%% *}"
  DB_PORT="${parsed##* }"

  DB_NAME=""
  if [[ "${SUJISTUDY_DB_URL:-}" =~ ^jdbc:mysql://[^/]+/([^?]+) ]]; then
    DB_NAME="${BASH_REMATCH[1]}"
  fi
  [ -n "$DB_NAME" ] || DB_NAME="sujistudy"
  if [[ ! "$DB_NAME" =~ ^[A-Za-z0-9_]+$ ]]; then
    warn "数据库名 ${DB_NAME} 含特殊字符，跳过自动建库，请手工创建。"
    DB_NAME=""
  fi

  DB_USER="${SUJISTUDY_DB_USER:-sujistudy}"

  REDIS_HOST="${SUJISTUDY_REDIS_HOST:-127.0.0.1}"
  REDIS_PORT="${SUJISTUDY_REDIS_PORT:-6379}"

  RABBITMQ_HOST="${SUJISTUDY_RABBITMQ_HOST:-127.0.0.1}"
  RABBITMQ_PORT="${SUJISTUDY_RABBITMQ_PORT:-5672}"

  parsed="$(parse_endpoint "${SUJISTUDY_MINIO_ENDPOINT:-http://127.0.0.1:9000}" 127.0.0.1 9000)"
  MINIO_HOST="${parsed%% *}"
  MINIO_PORT="${parsed##* }"

  parsed="$(parse_endpoint "${SUJISTUDY_QDRANT_URL:-http://127.0.0.1:6333}" 127.0.0.1 6333)"
  QDRANT_HOST="${parsed%% *}"
  QDRANT_PORT="${parsed##* }"
}

# ---------------------------------------------------------------------------
# 中间件
# ---------------------------------------------------------------------------

start_optional_mysql_container() {
  if [ "$WITH_MYSQL" != true ]; then
    return 0
  fi
  section "启动可选 MySQL 容器（--with-mysql）"

  case "$DB_HOST" in
    localhost|127.0.0.1|::1) ;;
    *)
      warn "SUJISTUDY_DB_URL 指向远程主机 ${DB_HOST}，--with-mysql 只用于本机，已跳过。"
      return 0
      ;;
  esac

  if tcp_open "$DB_HOST" "$DB_PORT"; then
    warn "${DB_HOST}:${DB_PORT} 已被占用，跳过 Docker MySQL；脚本会直接复用现有数据库。"
    return 0
  fi

  if docker ps -a --filter "name=^${MYSQL_CONTAINER_NAME}$" --format '{{.Names}}' | grep -qx "$MYSQL_CONTAINER_NAME"; then
    info "容器 ${MYSQL_CONTAINER_NAME} 已存在，直接启动"
    docker start "$MYSQL_CONTAINER_NAME" >/dev/null
    ok "已启动 ${MYSQL_CONTAINER_NAME}"
    return 0
  fi

  # 口令通过临时 env 文件注入，不出现在 docker run 命令行里
  local env_tmp
  env_tmp="$(umask 077 && mktemp)"
  {
    printf 'MYSQL_ROOT_PASSWORD=%s\n' "${SUJISTUDY_DB_PASSWORD:-}"
    printf 'MYSQL_DATABASE=%s\n' "${DB_NAME:-sujistudy}"
    printf 'MYSQL_USER=%s\n' "$DB_USER"
    printf 'MYSQL_PASSWORD=%s\n' "${SUJISTUDY_DB_PASSWORD:-}"
  } >"$env_tmp"

  local started=false
  if docker run -d \
    --name "$MYSQL_CONTAINER_NAME" \
    --restart unless-stopped \
    -p "127.0.0.1:${DB_PORT}:3306" \
    --env-file "$env_tmp" \
    -v "${MYSQL_VOLUME_NAME}:/var/lib/mysql" \
    mysql:8.0 \
    --character-set-server=utf8mb4 \
    --collation-server=utf8mb4_unicode_ci >/dev/null; then
    started=true
  fi
  rm -f "$env_tmp"

  if [ "$started" = true ]; then
    ok "已启动 ${MYSQL_CONTAINER_NAME}，数据卷 ${MYSQL_VOLUME_NAME} 保留"
    return 0
  fi
  err "Docker MySQL 启动失败，请检查镜像拉取与 3306 占用。"
  return 1
}

start_middleware() {
  section "启动中间件"
  if [ ! -f "$COMPOSE_FILE" ]; then
    err "找不到 $COMPOSE_FILE"
    return 1
  fi

  if compose config --services 2>/dev/null | grep -qx "mysql"; then
    MYSQL_IN_COMPOSE=true
    info "infra/docker-compose.yml 含 mysql 服务，MySQL 按容器等待"
  else
    MYSQL_IN_COMPOSE=false
    info "infra/docker-compose.yml 不含 mysql 服务，MySQL 按宿主服务检测"
  fi

  info "docker compose up -d（redis、rabbitmq、minio、qdrant）"
  if compose up -d; then
    ok "中间件容器已提交启动"
  else
    # 同名容器若由 compose 之外的方式创建（例如手工 docker run），compose 无法接管，
    # 会因名称冲突报错。四个端口都已就绪时继续，避免阻断后续步骤。
    warn "docker compose up -d 返回非零退出码，先检查四个端口是否已就绪。"
    local all_ready=true
    local port
    for port in "$REDIS_PORT" "$RABBITMQ_PORT" "$MINIO_PORT" "$QDRANT_PORT"; do
      if ! tcp_open 127.0.0.1 "$port"; then
        all_ready=false
      fi
    done
    if [ "$all_ready" != true ]; then
      err "docker compose up -d 失败且中间件端口未全部就绪，请检查 Docker 守护进程与镜像拉取。"
      err "排查：docker compose --env-file infra/.env -f infra/docker-compose.yml ps"
      return 1
    fi
    warn "Redis、RabbitMQ、MinIO、Qdrant 端口均在监听，继续部署。"
    warn "常见原因：同名容器由本 compose 之外的方式创建（例如手工 docker run），compose 无法接管。"
    warn "如需由 compose 统一管理，先自行删除同名外部容器，再重跑本脚本。"
  fi
  start_optional_mysql_container || return 1
  return 0
}

wait_middleware() {
  section "等待中间件就绪（最多 ${HEALTH_TIMEOUT_SECONDS} 秒）"

  local names=("MySQL" "Redis" "RabbitMQ" "MinIO" "Qdrant")
  local hosts=("$DB_HOST" "$REDIS_HOST" "$RABBITMQ_HOST" "$MINIO_HOST" "$QDRANT_HOST")
  local ports=("$DB_PORT" "$REDIS_PORT" "$RABBITMQ_PORT" "$MINIO_PORT" "$QDRANT_PORT")
  local ready=(false false false false false)
  local total=${#names[@]}
  local deadline=$(( $(date +%s) + HEALTH_TIMEOUT_SECONDS ))
  local i pending

  while :; do
    pending=0
    i=0
    while [ "$i" -lt "$total" ]; do
      if [ "${ready[$i]}" != true ]; then
        if tcp_open "${hosts[$i]}" "${ports[$i]}"; then
          ready[$i]=true
        else
          pending=$(( pending + 1 ))
        fi
      fi
      i=$(( i + 1 ))
    done
    if [ "$pending" -eq 0 ]; then
      break
    fi
    if [ "$(date +%s)" -ge "$deadline" ]; then
      break
    fi
    sleep 2
  done

  local hard_failure=false
  i=0
  while [ "$i" -lt "$total" ]; do
    if [ "${ready[$i]}" = true ]; then
      ok "${names[$i]} 已监听 ${hosts[$i]}:${ports[$i]}"
    elif [ "$i" -eq 0 ] && [ "$MYSQL_IN_COMPOSE" != true ]; then
      MYSQL_UNMET=true
      warn "MySQL 未监听 ${hosts[$i]}:${ports[$i]}，记为需要手动准备"
    elif [ "$i" -eq 0 ]; then
      hard_failure=true
      err "MySQL 容器在 ${HEALTH_TIMEOUT_SECONDS} 秒内未监听 ${hosts[$i]}:${ports[$i]}"
      err "排查：docker compose --env-file infra/.env -f infra/docker-compose.yml ps"
      err "查看日志：docker logs sujistudy-mysql"
    else
      hard_failure=true
      err "${names[$i]} 在 ${HEALTH_TIMEOUT_SECONDS} 秒内未监听 ${hosts[$i]}:${ports[$i]}"
      err "排查：docker compose --env-file infra/.env -f infra/docker-compose.yml ps"
      err "查看日志：docker logs sujistudy-$(printf '%s' "${names[$i]}" | tr '[:upper:]' '[:lower:]')"
    fi
    i=$(( i + 1 ))
  done

  if [ "$MYSQL_UNMET" = true ]; then
    warn "infra/docker-compose.yml 没有 mysql 服务，脚本不会强行拉起数据库。"
    warn "准备方式一：安装本机 MySQL 8 并启动服务。"
    warn "准备方式二：bash scripts/deploy-local.sh --with-mysql（用 Docker 起 mysql:8.0，占用 3306）。"
    warn "安装提示：$(install_hint mysql)"
  fi

  if [ "$hard_failure" = true ]; then
    return 1
  fi
  return 0
}

# ---------------------------------------------------------------------------
# 业务库
# ---------------------------------------------------------------------------

ensure_database() {
  section "准备业务库"
  if [ -z "$DB_NAME" ]; then
    warn "库名不可用，跳过自动建库"
    return 0
  fi

  local create_sql="CREATE DATABASE IF NOT EXISTS ${DB_NAME} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"

  if command -v mysql >/dev/null 2>&1; then
    if MYSQL_PWD="${SUJISTUDY_DB_PASSWORD:-}" mysql \
      -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" \
      --connect-timeout=5 -e "$create_sql" >/dev/null 2>&1; then
      ok "已确认业务库 ${DB_NAME} 存在"
      return 0
    fi
    if MYSQL_PWD="${SUJISTUDY_DB_PASSWORD:-}" mysql \
      -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" \
      --connect-timeout=5 -e "USE ${DB_NAME};" >/dev/null 2>&1; then
      ok "业务库 ${DB_NAME} 已可访问"
      return 0
    fi
    warn "用 ${DB_USER}@${DB_HOST}:${DB_PORT} 建库或访问失败，需要管理员手工建库与授权："
    warn "  ${create_sql}"
    warn "  GRANT ALL PRIVILEGES ON ${DB_NAME}.* TO '${DB_USER}'@'localhost';"
    return 0
  fi

  warn "未找到 mysql 客户端命令，跳过自动建库。若后端启动时报库不存在，手工执行："
  warn "  ${create_sql}"
  return 0
}

# ---------------------------------------------------------------------------
# 后端
# ---------------------------------------------------------------------------

jar_needs_build() {
  [ -f "$JAR_PATH" ] || return 0
  local newer
  newer="$(find "$ROOT_DIR/server/src" "$ROOT_DIR/server/pom.xml" -newer "$JAR_PATH" -print 2>/dev/null | wc -l | tr -d ' ')"
  [ "${newer:-0}" -gt 0 ]
}

ensure_jar() {
  section "准备后端 jar"
  if ! jar_needs_build; then
    ok "jar 已是最新，跳过打包"
    return 0
  fi
  info "jar 不存在或源码比 jar 新，执行 ./mvnw -q -DskipTests package"
  if [ -x "$ROOT_DIR/server/mvnw" ]; then
    ( cd "$ROOT_DIR/server" && ./mvnw -q -DskipTests package )
  else
    ( cd "$ROOT_DIR/server" && bash ./mvnw -q -DskipTests package )
  fi
  ok "后端 jar 打包完成"
  return 0
}

start_backend() {
  section "启动后端"
  mkdir -p "$LOG_DIR"

  local existing_pid=""
  existing_pid="$(read_pid "$BACKEND_PID_FILE" || true)"
  if [ -n "$existing_pid" ] && pid_running "$existing_pid" && pid_matches "$existing_pid" "${BACKEND_MARKERS[@]}"; then
    ok "后端已在运行（PID ${existing_pid}），跳过启动"
    BACKEND_MANAGED=true
    return 0
  fi

  if tcp_open 127.0.0.1 "$BACKEND_PORT"; then
    warn "端口 ${BACKEND_PORT} 已被其他进程占用，脚本不会结束它。"
    warn "如需由本脚本托管，请先手工停止占用 ${BACKEND_PORT} 的进程再重跑。"
    BACKEND_MANAGED=false
    return 0
  fi

  rm -f "$BACKEND_PID_FILE"
  # 工作目录固定为仓库根目录，application.yml 的 ./server/.env 才能被读到
  (
    cd "$ROOT_DIR" || exit 1
    nohup java -jar "$JAR_PATH" >>"$BACKEND_LOG" 2>&1 &
    echo $! >"$BACKEND_PID_FILE"
  )
  BACKEND_MANAGED=true
  ok "后端已在后台启动，日志 logs/backend.log，PID 写入 logs/backend.pid"
  return 0
}

wait_backend() {
  section "等待后端就绪（最多 ${BACKEND_TIMEOUT_SECONDS} 秒）"
  if [ "$BACKEND_MANAGED" != true ]; then
    warn "后端由外部进程占用 ${BACKEND_PORT}，跳过 HTTP 就绪检查"
    return 0
  fi

  local deadline=$(( $(date +%s) + BACKEND_TIMEOUT_SECONDS ))
  local pid=""
  pid="$(read_pid "$BACKEND_PID_FILE" || true)"

  while :; do
    if http_ok "http://127.0.0.1:${BACKEND_PORT}/api/setup/status" "$BACKEND_PORT"; then
      ok "后端已响应 http://127.0.0.1:${BACKEND_PORT}/api/setup/status"
      return 0
    fi
    if [ -n "$pid" ] && ! pid_running "$pid"; then
      err "后端进程已退出，末 40 行日志："
      tail -n 40 "$BACKEND_LOG" >&2 || true
      err "常见原因：MySQL 未就绪、数据库账号无权限、8080 被占用。"
      return 1
    fi
    if [ "$(date +%s)" -ge "$deadline" ]; then
      err "后端 ${BACKEND_TIMEOUT_SECONDS} 秒内未返回 200，末 40 行日志："
      tail -n 40 "$BACKEND_LOG" >&2 || true
      return 1
    fi
    sleep 2
  done
}

# ---------------------------------------------------------------------------
# 前端
# ---------------------------------------------------------------------------

ensure_node_modules() {
  if [ -d "$ROOT_DIR/client/node_modules" ]; then
    ok "client/node_modules 已存在，跳过依赖安装"
    return 0
  fi
  if [ -f "$ROOT_DIR/client/package-lock.json" ]; then
    info "执行 npm ci"
    ( cd "$ROOT_DIR/client" && npm ci --silent )
  else
    warn "缺少 package-lock.json，改用 npm install"
    ( cd "$ROOT_DIR/client" && npm install --silent )
  fi
  ok "前端依赖安装完成"
  return 0
}

start_frontend() {
  section "启动前端"
  mkdir -p "$LOG_DIR"

  local existing_pid=""
  existing_pid="$(read_pid "$FRONTEND_PID_FILE" || true)"
  if [ -n "$existing_pid" ] && pid_running "$existing_pid" && pid_matches "$existing_pid" "${FRONTEND_MARKERS[@]}"; then
    ok "前端已在运行（PID ${existing_pid}），跳过启动"
    FRONTEND_MANAGED=true
    return 0
  fi

  if tcp_open 127.0.0.1 "$FRONTEND_PORT"; then
    warn "端口 ${FRONTEND_PORT} 已被其他进程占用，脚本不会结束它。"
    warn "vite.config.ts 默认端口也是 5173，占用期间本脚本不再另起前端。"
    FRONTEND_MANAGED=false
    return 0
  fi

  ensure_node_modules || return 1

  rm -f "$FRONTEND_PID_FILE"
  (
    cd "$ROOT_DIR/client" || exit 1
    nohup npm run dev -- --port "$FRONTEND_PORT" --strictPort >>"$FRONTEND_LOG" 2>&1 &
    echo $! >"$FRONTEND_PID_FILE"
  )
  FRONTEND_MANAGED=true
  ok "前端已在后台启动，日志 logs/frontend.log，PID 写入 logs/frontend.pid"
  return 0
}

wait_frontend() {
  section "等待前端就绪（最多 ${FRONTEND_TIMEOUT_SECONDS} 秒）"
  if [ "$FRONTEND_MANAGED" != true ]; then
    warn "前端由外部进程占用 ${FRONTEND_PORT}，跳过 HTTP 就绪检查"
    return 0
  fi

  local deadline=$(( $(date +%s) + FRONTEND_TIMEOUT_SECONDS ))
  local pid=""
  pid="$(read_pid "$FRONTEND_PID_FILE" || true)"

  while :; do
    if http_ok "http://127.0.0.1:${FRONTEND_PORT}/" "$FRONTEND_PORT"; then
      ok "前端已响应 http://127.0.0.1:${FRONTEND_PORT}/"
      return 0
    fi
    if [ -n "$pid" ] && ! pid_running "$pid"; then
      err "前端进程已退出，末 40 行日志："
      tail -n 40 "$FRONTEND_LOG" >&2 || true
      return 1
    fi
    if [ "$(date +%s)" -ge "$deadline" ]; then
      err "前端 ${FRONTEND_TIMEOUT_SECONDS} 秒内未返回 200，末 40 行日志："
      tail -n 40 "$FRONTEND_LOG" >&2 || true
      return 1
    fi
    sleep 2
  done
}

# ---------------------------------------------------------------------------
# 停止与清理
# ---------------------------------------------------------------------------

stop_one() {
  local label="$1"
  local pid_file="$2"
  local port="$3"
  shift 3
  local markers=("$@")

  local pid=""
  pid="$(read_pid "$pid_file" || true)"

  if [ -n "$pid" ] && pid_running "$pid"; then
    if pid_matches "$pid" "${markers[@]}"; then
      stop_pid_tree "$pid"
      rm -f "$pid_file"
      ok "${label} 已停止（PID ${pid}）"
      return 0
    fi
    warn "${label} 的 PID ${pid} 命令行不含预期标记，疑似 PID 复用，未结束该进程；已清理 PID 文件。"
    rm -f "$pid_file"
    return 0
  fi

  rm -f "$pid_file"
  if tcp_open 127.0.0.1 "$port"; then
    warn "${label} 端口 ${port} 仍在监听，但不在本脚本托管范围，未结束该进程。"
  else
    info "${label} 未运行"
  fi
  return 0
}

stop_app() {
  section "停止后端与前端"
  stop_one "前端" "$FRONTEND_PID_FILE" "$FRONTEND_PORT" "${FRONTEND_MARKERS[@]}"
  stop_one "后端" "$BACKEND_PID_FILE" "$BACKEND_PORT" "${BACKEND_MARKERS[@]}"
}

clean_all() {
  stop_app

  if ! command -v docker >/dev/null 2>&1; then
    warn "未找到 docker 命令，跳过中间件停止。后端与前端已处理完毕。"
    return 0
  fi

  section "停止中间件容器"
  if docker ps --filter "name=^${MYSQL_CONTAINER_NAME}$" --format '{{.Names}}' | grep -qx "$MYSQL_CONTAINER_NAME"; then
    # 只停不删：容器与数据卷都保留，补齐数据库后重跑脚本即可
    docker stop "$MYSQL_CONTAINER_NAME" >/dev/null 2>&1 || true
    ok "已停止可选 MySQL 容器 ${MYSQL_CONTAINER_NAME}（容器与数据卷保留）"
  fi

  if [ -f "$COMPOSE_FILE" ] && [ -f "$INFRA_ENV" ]; then
    # 刻意不加 -v，数据卷必须保留
    if compose down; then
      ok "中间件容器与网络已删除"
    else
      warn "docker compose down 返回非零退出码，可能有同名容器不在 compose 管理下（例如手工 docker run 创建），请自行停掉。"
    fi
  else
    warn "缺少 infra/docker-compose.yml 或 infra/.env，跳过 compose down"
  fi

  warn "数据卷全部保留：redis-data、rabbitmq-data、minio-data、qdrant-data，以及可选的 ${MYSQL_VOLUME_NAME}。"
  warn "compose 之外创建的同名容器不受 --clean 影响，需自行 docker stop。"
  warn "需要彻底清空数据时自行执行 docker volume ls 与 docker volume rm，脚本不会代劳。"
}

# ---------------------------------------------------------------------------
# 汇总
# ---------------------------------------------------------------------------

collect_optional_requirements() {
  if [ -z "${SUJISTUDY_MAGPIE_BASE_URL:-}" ] || [ -z "${SUJISTUDY_MAGPIE_API_KEY:-}" ]; then
    UNMET_REQUIREMENTS+=("模型密钥：server/.env 里 SUJISTUDY_MAGPIE_BASE_URL 与 SUJISTUDY_MAGPIE_API_KEY 为空，可在网页的模型设置里按槽位填写")
  fi
  if [ "${SUJISTUDY_DOC_PARSER:-pdfbox}" = "mineru" ] && ! tcp_open 127.0.0.1 8101; then
    UNMET_REQUIREMENTS+=("文档解析侧车：SUJISTUDY_DOC_PARSER=mineru 但 8101 未监听，先运行 scripts/mineru-up.ps1，或把该键改为 pdfbox")
  fi
  if ! command -v ffmpeg >/dev/null 2>&1; then
    UNMET_REQUIREMENTS+=("FFmpeg：PATH 里没有 ffmpeg，视频转码与抽帧不可用，安装后重跑本脚本")
  fi
}

print_summary() {
  section "部署结果"
  printf '  前端地址        http://localhost:%s\n' "$FRONTEND_PORT"
  printf '  后端地址        http://127.0.0.1:%s\n' "$BACKEND_PORT"
  printf '  初始化状态接口  http://127.0.0.1:%s/api/setup/status\n' "$BACKEND_PORT"
  printf '  RabbitMQ 管理台 http://localhost:15672\n'
  printf '  MinIO 控制台    http://localhost:9001\n'
  printf '\n'
  printf '  管理员账号      root\n'
  printf '  密码来源        server/.env 的 SUJISTUDY_ROOT_PASSWORD（本脚本不打印该值）\n'
  if [ -z "${SUJISTUDY_ROOT_PASSWORD:-}" ]; then
    printf '  该键为空时不会预建 root，首次打开网页按 SetupWizard 向导创建首位管理员。\n'
  fi
  printf '\n'
  printf '  后端日志        logs/backend.log\n'
  printf '  前端日志        logs/frontend.log\n'
  printf '  停止前后端      bash scripts/deploy-local.sh --stop\n'
  printf '  停止全部        bash scripts/deploy-local.sh --clean\n'

  if [ ${#UNMET_REQUIREMENTS[@]} -gt 0 ]; then
    printf '\n'
    warn "以下前置条件尚未满足，相关功能会受限："
    local item
    for item in "${UNMET_REQUIREMENTS[@]}"; do
      printf '  - %s\n' "$item" >&2
    done
  fi
}

# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help)
      usage
      exit 0
      ;;
    --stop)
      # --clean 同时出现时以 --clean 为准，保证与 PowerShell 版一致
      if [ "$ACTION" != "clean" ]; then
        ACTION="stop"
      fi
      ;;
    --clean)
      ACTION="clean"
      ;;
    --with-mysql)
      WITH_MYSQL=true
      ;;
    *)
      err "未知参数：$1（用 --help 查看用法）"
      exit 1
      ;;
  esac
  shift
done

case "$ACTION" in
  stop)
    stop_app
    ok "后端与前端已停止，中间件容器保持运行。"
    exit 0
    ;;
  clean)
    clean_all
    ok "已停止前后端与中间件容器，数据卷保留。"
    exit 0
    ;;
esac

printf '速吉学习一键本地部署（平台：%s）\n仓库：%s\n' "$OS_KIND" "$ROOT_DIR"

check_dependencies || exit 1
ensure_env_files || exit 1

load_env_file "$SERVER_ENV"
load_env_file "$INFRA_ENV"
resolve_endpoints

start_middleware || exit 1
wait_middleware || exit 1

if [ "$MYSQL_UNMET" = true ]; then
  UNMET_REQUIREMENTS+=("MySQL：${DB_HOST}:${DB_PORT} 未监听；安装本机 MySQL 8 并启动，或执行 --with-mysql")
  collect_optional_requirements
  warn "MySQL 不可用，后端无法启动。剩余准备动作照常执行：打包 jar 与安装前端依赖。"
  ensure_jar || warn "后端打包未完成，补齐数据库后重跑本脚本"
  ensure_node_modules || warn "前端依赖未安装完成，补齐数据库后重跑本脚本"
  print_summary
  err "补齐 MySQL 后重跑 bash scripts/deploy-local.sh 即可完成部署。"
  exit 2
fi

ensure_database
ensure_jar || exit 1

start_backend
wait_backend || exit 1

start_frontend || exit 1
wait_frontend || exit 1

collect_optional_requirements
print_summary
ok "本地部署完成"
