#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BACKUP_DIR="${SUJISTUDY_BACKUP_DIR:-/var/backups/sujistudy}"
RETENTION_DAYS="${SUJISTUDY_BACKUP_RETENTION_DAYS:-7}"
MYSQL_CONTAINER="${SUJISTUDY_MYSQL_CONTAINER:-sujistudy-mysql}"
MINIO_CONTAINER="${SUJISTUDY_MINIO_CONTAINER:-sujistudy-minio}"
QDRANT_CONTAINER="${SUJISTUDY_QDRANT_CONTAINER:-sujistudy-qdrant}"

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

if ! [[ "$RETENTION_DAYS" =~ ^[0-9]+$ ]] || [ "$RETENTION_DAYS" -lt 1 ]; then
  echo "无效的 SUJISTUDY_BACKUP_RETENTION_DAYS：$RETENTION_DAYS" >&2
  exit 1
fi

DB_HOST="${SUJISTUDY_DB_HOST:-127.0.0.1}"
DB_PORT="${SUJISTUDY_DB_PORT:-3306}"
DB_NAME="${SUJISTUDY_DB_NAME:-sujistudy}"
DB_USER="${SUJISTUDY_DB_USER:-sujistudy}"
DB_PASSWORD="${SUJISTUDY_DB_PASSWORD:-}"

if [ -n "${SUJISTUDY_DB_URL:-}" ] && [[ "${SUJISTUDY_DB_URL}" =~ ^jdbc:mysql://([^:/?]+)(:([0-9]+))?/([^?]+) ]]; then
  [ -n "${SUJISTUDY_DB_HOST:-}" ] || DB_HOST="${BASH_REMATCH[1]}"
  if [ -z "${SUJISTUDY_DB_PORT:-}" ] && [ -n "${BASH_REMATCH[3]}" ]; then
    DB_PORT="${BASH_REMATCH[3]}"
  fi
  [ -n "${SUJISTUDY_DB_NAME:-}" ] || DB_NAME="${BASH_REMATCH[4]}"
fi

if [ -z "$DB_PASSWORD" ]; then
  echo "缺少 SUJISTUDY_DB_PASSWORD，无法执行 MySQL 备份" >&2
  exit 1
fi

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR" 2>/dev/null || true

TIMESTAMP="$(date +%Y%m%d-%H%M%S)"
DB_ARCHIVE="$BACKUP_DIR/sujistudy-db-$TIMESTAMP.sql.gz"
DB_ARCHIVE_TMP="$WORK_DIR/db.sql.gz"
META_STAGE="$WORK_DIR/meta-stage"
mkdir -p "$META_STAGE"
META_ARCHIVE="$BACKUP_DIR/sujistudy-meta-$TIMESTAMP.tar.gz"
META_ARCHIVE_TMP="$WORK_DIR/meta.tar.gz"

container_running() {
  local name="$1"
  command -v docker >/dev/null 2>&1 || return 1
  [ "$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null || true)" = "true" ]
}

if container_running "$MYSQL_CONTAINER"; then
  ENV_TMP="$WORK_DIR/mysql.env"
  (umask 077 && printf 'MYSQL_PWD=%s\n' "$DB_PASSWORD" > "$ENV_TMP")
  docker exec --env-file "$ENV_TMP" "$MYSQL_CONTAINER" \
    mysqldump -u"$DB_USER" --single-transaction --no-tablespaces --routines --triggers --quick --databases "$DB_NAME" \
    | gzip -c > "$DB_ARCHIVE_TMP"
elif command -v mysqldump >/dev/null 2>&1; then
  export MYSQL_PWD="$DB_PASSWORD"
  mysqldump -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" \
    --single-transaction --no-tablespaces --routines --triggers --quick --databases "$DB_NAME" \
    | gzip -c > "$DB_ARCHIVE_TMP"
else
  echo "未找到运行中的 MySQL 容器（$MYSQL_CONTAINER）或本地 mysqldump 命令" >&2
  exit 1
fi

if [ ! -s "$DB_ARCHIVE_TMP" ] || ! gzip -t "$DB_ARCHIVE_TMP"; then
  echo "数据库备份文件校验失败：$DB_ARCHIVE_TMP" >&2
  exit 1
fi

chmod 600 "$DB_ARCHIVE_TMP"
mv "$DB_ARCHIVE_TMP" "$DB_ARCHIVE"

inspect_data_target() {
  local label="$1"
  local dir_path="$2"
  local container="$3"
  local mount_dest="$4"
  if [ -n "$dir_path" ] && [ -d "$dir_path" ]; then
    local size_summary
    size_summary="$(du -sh "$dir_path" 2>/dev/null | awk '{print $1}' || printf 'unknown')"
    printf '%s_mode=host_dir\n%s_path=%s\n%s_size=%s\n' "$label" "$label" "$dir_path" "$label" "$size_summary"
    return 0
  fi
  if container_running "$container"; then
    local source_path
    source_path="$(docker inspect -f "{{range .Mounts}}{{if eq .Destination \"$mount_dest\"}}{{.Source}}{{end}}{{end}}" "$container" 2>/dev/null || true)"
    local container_size
    container_size="$(docker exec "$container" du -sh "$mount_dest" 2>/dev/null | awk '{print $1}' || printf 'unknown')"
    printf '%s_mode=container\n%s_container=%s\n%s_source=%s\n%s_size=%s\n' \
      "$label" "$label" "$container" "$label" "${source_path:-unknown}" "$label" "$container_size"
    return 0
  fi
  printf '%s_mode=unavailable\n' "$label"
}

MANIFEST_FILE="$META_STAGE/manifest.txt"
DB_BYTES="$(wc -c < "$DB_ARCHIVE" | tr -d ' ')"
DB_SHA256="unavailable"
if command -v sha256sum >/dev/null 2>&1; then
  DB_SHA256="$(sha256sum "$DB_ARCHIVE" | awk '{print $1}')"
fi

{
  printf 'timestamp=%s\n' "$TIMESTAMP"
  printf 'db_name=%s\n' "$DB_NAME"
  printf 'db_archive=%s\n' "$(basename "$DB_ARCHIVE")"
  printf 'db_archive_bytes=%s\n' "$DB_BYTES"
  printf 'db_archive_sha256=%s\n' "$DB_SHA256"
  inspect_data_target "minio" "${SUJISTUDY_MINIO_DATA_DIR:-}" "$MINIO_CONTAINER" "/bitnami/minio/data"
  inspect_data_target "qdrant" "${SUJISTUDY_QDRANT_DATA_DIR:-}" "$QDRANT_CONTAINER" "/qdrant/storage"
  printf 'disk_summary=%s\n' "$(df -Pm "$BACKUP_DIR" | awk 'NR==2 {printf "avail_mb=%s used_pct=%s", $4, $5}')"
} > "$MANIFEST_FILE"

tar -czf "$META_ARCHIVE_TMP" -C "$META_STAGE" manifest.txt
chmod 600 "$META_ARCHIVE_TMP"
mv "$META_ARCHIVE_TMP" "$META_ARCHIVE"

find "$BACKUP_DIR" -maxdepth 1 -type f \
  \( -name 'sujistudy-db-*.sql.gz' -o -name 'sujistudy-meta-*.tar.gz' \) \
  -mtime +"$RETENTION_DAYS" -delete

echo "备份完成：$DB_ARCHIVE（${DB_BYTES} bytes），摘要：$META_ARCHIVE"
