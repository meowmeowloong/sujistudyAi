#!/usr/bin/env bash
set -euo pipefail

FORCE=false
for arg in "$@"; do
  case "$arg" in
    --force|-f)
      FORCE=true
      ;;
    *)
      echo "未知参数：$arg（支持 --force）" >&2
      exit 1
      ;;
  esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
INFRA_EXAMPLE="$ROOT_DIR/infra/.env.example"
INFRA_ENV="$ROOT_DIR/infra/.env"
SERVER_EXAMPLE="$ROOT_DIR/server/.env.example"
SERVER_ENV="$ROOT_DIR/server/.env"

random_hex() {
  local byte_len="$1"
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex "$byte_len"
  elif [ -r /dev/urandom ]; then
    od -An -N "$byte_len" -tx1 /dev/urandom | tr -d ' \n'
    echo
  else
    echo "无法获取安全随机数生成器（缺少 openssl 与 /dev/urandom）" >&2
    exit 1
  fi
}

render_env() {
  local template="$1"
  local target="$2"
  local tmp
  tmp="$(mktemp)"
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
      SUJISTUDY_DB_PASSWORD=*) echo "SUJISTUDY_DB_PASSWORD=$DB_PASS" ;;
      SUJISTUDY_REDIS_PASSWORD=*) echo "SUJISTUDY_REDIS_PASSWORD=$REDIS_PASS" ;;
      SUJISTUDY_RABBITMQ_PASSWORD=*) echo "SUJISTUDY_RABBITMQ_PASSWORD=$RABBITMQ_PASS" ;;
      SUJISTUDY_MINIO_SECRET_KEY=*) echo "SUJISTUDY_MINIO_SECRET_KEY=$MINIO_PASS" ;;
      SUJISTUDY_JWT_SECRET=*) echo "SUJISTUDY_JWT_SECRET=$JWT_SECRET" ;;
      SUJISTUDY_SECRET_KEY=*) echo "SUJISTUDY_SECRET_KEY=$SECRET_KEY" ;;
      SUJISTUDY_ADMIN_TOKEN=*) echo "SUJISTUDY_ADMIN_TOKEN=$ADMIN_TOKEN" ;;
      *) echo "$line" ;;
    esac
  done < "$template" > "$tmp"
  chmod 600 "$tmp"
  mv "$tmp" "$target"
}

if [ "$FORCE" = false ] && [ -f "$INFRA_ENV" ] && [ -f "$SERVER_ENV" ]; then
  echo "已存在 infra/.env 与 server/.env，跳过生成。如需重新生成请传入 --force。"
  exit 0
fi

DB_PASS="$(random_hex 16)"
REDIS_PASS="$(random_hex 16)"
RABBITMQ_PASS="$(random_hex 16)"
MINIO_PASS="$(random_hex 16)"
JWT_SECRET="$(random_hex 32)"
SECRET_KEY="$(random_hex 32)"
ADMIN_TOKEN="$(random_hex 32)"

if [ "$FORCE" = true ] || [ ! -f "$INFRA_ENV" ]; then
  render_env "$INFRA_EXAMPLE" "$INFRA_ENV"
  echo "已生成 infra/.env"
else
  echo "已存在 infra/.env，保留现有文件（传入 --force 可覆盖）。"
fi

if [ "$FORCE" = true ] || [ ! -f "$SERVER_ENV" ]; then
  render_env "$SERVER_EXAMPLE" "$SERVER_ENV"
  echo "已生成 server/.env"
else
  echo "已存在 server/.env，保留现有文件（传入 --force 可覆盖）。"
fi
