#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MYSQL_CONTAINER="${SUJISTUDY_MYSQL_CONTAINER:-sujistudy-mysql}"
REDIS_CONTAINER="${SUJISTUDY_REDIS_CONTAINER:-sujistudy-redis}"
RABBITMQ_CONTAINER="${SUJISTUDY_RABBITMQ_CONTAINER:-sujistudy-rabbitmq}"

WORK_DIR="$(umask 077 && mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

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
      if [ -n "${!key+x}" ]; then
        continue
      fi
      if [[ "$val" =~ ^\"(.*)\"$ ]]; then
        val="${BASH_REMATCH[1]}"
      elif [[ "$val" =~ ^\'(.*)\'$ ]]; then
        val="${BASH_REMATCH[1]}"
      fi
      export "$key=$val"
    fi
  done < "$file"
}

if [ -n "${SUJISTUDY_ENV_FILE:-}" ]; then
  load_env_file "$SUJISTUDY_ENV_FILE"
else
  load_env_file "/etc/sujistudy/sujistudy.env"
  load_env_file "/etc/sujistudy/secrets.env"
  load_env_file "$ROOT_DIR/server/.env"
  load_env_file "$ROOT_DIR/infra/.env"
fi

FAILURES=0

pass() {
  printf '[OK]   %s: %s\n' "$1" "$2"
}

fail() {
  printf '[FAIL] %s: %s\n' "$1" "$2" >&2
  FAILURES=$((FAILURES + 1))
}

container_running() {
  local name="$1"
  command -v docker >/dev/null 2>&1 || return 1
  [ "$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null || true)" = "true" ]
}

tcp_check() {
  local host="$1"
  local port="$2"
  if command -v timeout >/dev/null 2>&1; then
    timeout 3 bash -c "exec 3<>/dev/tcp/$host/$port" >/dev/null 2>&1
  else
    bash -c "exec 3<>/dev/tcp/$host/$port" >/dev/null 2>&1
  fi
}

# 1. 后端健康检查
BACKEND_URL="${SUJISTUDY_BACKEND_URL:-http://127.0.0.1:8080}"
PING_URL="${BACKEND_URL%/}/api/ping"
if PING_BODY="$(curl -fsS --max-time 5 "$PING_URL" 2>/dev/null)" && [[ "$PING_BODY" == *'"status":"ok"'* ]]; then
  pass "backend" "$PING_URL 返回正常"
else
  fail "backend" "$PING_URL 不可用或状态异常"
fi

# 2. MySQL
DB_HOST="${SUJISTUDY_DB_HOST:-127.0.0.1}"
DB_PORT="${SUJISTUDY_DB_PORT:-3306}"
DB_USER="${SUJISTUDY_DB_USER:-sujistudy}"
DB_PASSWORD="${SUJISTUDY_DB_PASSWORD:-}"
if [ -n "${SUJISTUDY_DB_URL:-}" ] && [[ "${SUJISTUDY_DB_URL}" =~ ^jdbc:mysql://([^:/?]+)(:([0-9]+))?/ ]]; then
  [ -n "${SUJISTUDY_DB_HOST:-}" ] || DB_HOST="${BASH_REMATCH[1]}"
  if [ -z "${SUJISTUDY_DB_PORT:-}" ] && [ -n "${BASH_REMATCH[3]}" ]; then
    DB_PORT="${BASH_REMATCH[3]}"
  fi
fi

if container_running "$MYSQL_CONTAINER" && [ -n "$DB_PASSWORD" ]; then
  MYSQL_ENV_TMP="$WORK_DIR/mysql.env"
  (umask 077 && printf 'MYSQL_PWD=%s\n' "$DB_PASSWORD" > "$MYSQL_ENV_TMP")
  if docker exec --env-file "$MYSQL_ENV_TMP" "$MYSQL_CONTAINER" mysqladmin ping -h 127.0.0.1 -u"$DB_USER" --silent >/dev/null 2>&1; then
    pass "mysql" "容器 $MYSQL_CONTAINER 响应正常"
  else
    fail "mysql" "容器 $MYSQL_CONTAINER 探活失败"
  fi
elif command -v mysqladmin >/dev/null 2>&1 && [ -n "$DB_PASSWORD" ]; then
  if MYSQL_PWD="$DB_PASSWORD" mysqladmin ping -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" --silent >/dev/null 2>&1; then
    pass "mysql" "$DB_HOST:$DB_PORT 响应正常"
  else
    fail "mysql" "$DB_HOST:$DB_PORT 探活失败"
  fi
elif tcp_check "$DB_HOST" "$DB_PORT"; then
  pass "mysql" "$DB_HOST:$DB_PORT TCP 端口可达"
else
  fail "mysql" "$DB_HOST:$DB_PORT 不可达"
fi

# 3. Redis
REDIS_HOST="${SUJISTUDY_REDIS_HOST:-127.0.0.1}"
REDIS_PORT="${SUJISTUDY_REDIS_PORT:-6379}"
REDIS_PASSWORD="${SUJISTUDY_REDIS_PASSWORD:-}"
if container_running "$REDIS_CONTAINER"; then
  REDIS_ENV_TMP="$WORK_DIR/redis.env"
  if [ -n "$REDIS_PASSWORD" ]; then
    (umask 077 && printf 'REDISCLI_AUTH=%s\n' "$REDIS_PASSWORD" > "$REDIS_ENV_TMP")
  else
    : > "$REDIS_ENV_TMP"
  fi
  if [ "$(docker exec --env-file "$REDIS_ENV_TMP" "$REDIS_CONTAINER" redis-cli ping 2>/dev/null || true)" = "PONG" ]; then
    pass "redis" "容器 $REDIS_CONTAINER 响应 PONG"
  else
    fail "redis" "容器 $REDIS_CONTAINER 探活失败"
  fi
elif command -v redis-cli >/dev/null 2>&1; then
  if [ "$(REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" ping 2>/dev/null || true)" = "PONG" ]; then
    pass "redis" "$REDIS_HOST:$REDIS_PORT 响应 PONG"
  else
    fail "redis" "$REDIS_HOST:$REDIS_PORT 探活失败"
  fi
elif tcp_check "$REDIS_HOST" "$REDIS_PORT"; then
  pass "redis" "$REDIS_HOST:$REDIS_PORT TCP 端口可达"
else
  fail "redis" "$REDIS_HOST:$REDIS_PORT 不可达"
fi

# 4. RabbitMQ
RABBITMQ_HOST="${SUJISTUDY_RABBITMQ_HOST:-127.0.0.1}"
RABBITMQ_PORT="${SUJISTUDY_RABBITMQ_PORT:-5672}"
if container_running "$RABBITMQ_CONTAINER"; then
  if docker exec "$RABBITMQ_CONTAINER" rabbitmq-diagnostics -q ping >/dev/null 2>&1; then
    pass "rabbitmq" "容器 $RABBITMQ_CONTAINER 节点健康"
  else
    fail "rabbitmq" "容器 $RABBITMQ_CONTAINER 探活失败"
  fi
elif tcp_check "$RABBITMQ_HOST" "$RABBITMQ_PORT"; then
  pass "rabbitmq" "$RABBITMQ_HOST:$RABBITMQ_PORT TCP 端口可达"
else
  fail "rabbitmq" "$RABBITMQ_HOST:$RABBITMQ_PORT 不可达"
fi

# 5. MinIO
MINIO_ENDPOINT="${SUJISTUDY_MINIO_ENDPOINT:-http://127.0.0.1:9000}"
MINIO_LIVE="${MINIO_ENDPOINT%/}/minio/health/live"
if curl -fsS --max-time 5 "$MINIO_LIVE" >/dev/null 2>&1; then
  pass "minio" "$MINIO_LIVE 响应正常"
else
  fail "minio" "$MINIO_LIVE 不可达"
fi

# 6. Qdrant
QDRANT_URL="${SUJISTUDY_QDRANT_URL:-http://127.0.0.1:6333}"
if curl -fsS --max-time 5 "${QDRANT_URL%/}/readyz" >/dev/null 2>&1 \
   || curl -fsS --max-time 5 "${QDRANT_URL%/}/healthz" >/dev/null 2>&1; then
  pass "qdrant" "$QDRANT_URL 健康检查通过"
else
  fail "qdrant" "$QDRANT_URL 不可达"
fi

# 7. Magpie
MAGPIE_RAW="${SUJISTUDY_MAGPIE_BASE_URL:-http://127.0.0.1:3425}"
MAGPIE_ROOT="${MAGPIE_RAW%/}"
MAGPIE_ROOT="${MAGPIE_ROOT%/v1}"
MAGPIE_MODELS_URL="${MAGPIE_ROOT}/v1/models"
MAGPIE_KEY="${SUJISTUDY_MAGPIE_API_KEY:-}"

if [ -n "$MAGPIE_KEY" ]; then
  CURL_CFG_TMP="$WORK_DIR/curl.cfg"
  (umask 077 && printf 'header = "Authorization: Bearer %s"\n' "$MAGPIE_KEY" > "$CURL_CFG_TMP")
  MAGPIE_CODE="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 5 --config "$CURL_CFG_TMP" "$MAGPIE_MODELS_URL" || printf '000')"
else
  MAGPIE_CODE="$(curl -sS -o /dev/null -w '%{http_code}' --max-time 5 "$MAGPIE_MODELS_URL" || printf '000')"
fi

if [[ "$MAGPIE_CODE" =~ ^(200|401|403)$ ]]; then
  pass "magpie" "$MAGPIE_MODELS_URL 可达（HTTP $MAGPIE_CODE）"
else
  fail "magpie" "$MAGPIE_MODELS_URL 不可达或异常（HTTP $MAGPIE_CODE）"
fi

# 8. 磁盘余量
DISK_PATH="${SUJISTUDY_DISK_CHECK_PATH:-/}"
DISK_MAX_PERCENT="${SUJISTUDY_DISK_MAX_PERCENT:-90}"
DISK_MIN_MB="${SUJISTUDY_DISK_MIN_MB:-1024}"
DISK_LINE="$(df -Pm "$DISK_PATH" 2>/dev/null | awk 'NR==2 {print $4, $5}')"
if [ -z "$DISK_LINE" ]; then
  fail "disk" "无法读取路径 $DISK_PATH 的磁盘余量"
else
  AVAIL_MB="${DISK_LINE%% *}"
  USED_PCT="${DISK_LINE##* }"
  USED_PCT="${USED_PCT%\%}"
  if [ "$USED_PCT" -ge "$DISK_MAX_PERCENT" ] || [ "$AVAIL_MB" -lt "$DISK_MIN_MB" ]; then
    fail "disk" "$DISK_PATH 磁盘空间不足（已用 ${USED_PCT}%，可用 ${AVAIL_MB} MiB）"
  else
    pass "disk" "$DISK_PATH 磁盘正常（已用 ${USED_PCT}%，可用 ${AVAIL_MB} MiB）"
  fi
fi

if [ "$FAILURES" -gt 0 ]; then
  echo "巡检失败：共有 $FAILURES 项异常" >&2
  exit 1
fi
echo "全部巡检项通过"
