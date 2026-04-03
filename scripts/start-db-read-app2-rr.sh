#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

ENV_FILE="${ENV_FILE:-${HOME}/app/env/.env.dev}"
IMAGE_NAME="${IMAGE_NAME:-jooyoonjang/jackpotchain-be:perf-test}"
NGINX_IMAGE="${NGINX_IMAGE:-nginx:1.27-alpine}"

APP_NETWORK="${APP_NETWORK:-dev-net}"
MONITORING_NETWORK="${MONITORING_NETWORK:-monitoring-net}"

SPRING_A_NAME="${SPRING_A_NAME:-jc-spring-dev-a}"
SPRING_B_NAME="${SPRING_B_NAME:-jc-spring-dev-b}"
NGINX_NAME="${NGINX_NAME:-jc-nginx-rr-dev}"
SINGLE_NAME="${SINGLE_NAME:-jc-spring-dev}"

SPRING_A_PORT="${SPRING_A_PORT:-8091}"
SPRING_B_PORT="${SPRING_B_PORT:-8092}"
NGINX_PORT="${NGINX_PORT:-8093}"

DB_POOL_MAX_SIZE="${DB_POOL_MAX_SIZE:-90}"
DB_POOL_MIN_IDLE="${DB_POOL_MIN_IDLE:-10}"
OVERLOAD_ENABLED="${OVERLOAD_ENABLED:-true}"
OVERLOAD_ACTIVE_THRESHOLD_RATIO="${OVERLOAD_ACTIVE_THRESHOLD_RATIO:-1.0}"
OVERLOAD_PENDING_THRESHOLD="${OVERLOAD_PENDING_THRESHOLD:-1200}"
OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO="${OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO:-0.85}"
OVERLOAD_CLOSE_PENDING_THRESHOLD="${OVERLOAD_CLOSE_PENDING_THRESHOLD:-200}"
OVERLOAD_MIN_OPEN_MILLIS="${OVERLOAD_MIN_OPEN_MILLIS:-1000}"
OVERLOAD_RETRY_AFTER_SECONDS="${OVERLOAD_RETRY_AFTER_SECONDS:-1}"
WALLET_ACTIVITIES_CACHE_ENABLED="${WALLET_ACTIVITIES_CACHE_ENABLED:-false}"
SPRING_CACHE_TYPE="${SPRING_CACHE_TYPE:-none}"
WALLET_ACTIVITIES_CACHE_TTL_SECONDS="${WALLET_ACTIVITIES_CACHE_TTL_SECONDS:-3}"
WALLET_ACTIVITIES_CACHE_LOCK_TTL_MILLIS="${WALLET_ACTIVITIES_CACHE_LOCK_TTL_MILLIS:-3000}"
WALLET_ACTIVITIES_CACHE_WAIT_TIMEOUT_MILLIS="${WALLET_ACTIVITIES_CACHE_WAIT_TIMEOUT_MILLIS:-500}"
WALLET_ACTIVITIES_CACHE_POLL_INTERVAL_MILLIS="${WALLET_ACTIVITIES_CACHE_POLL_INTERVAL_MILLIS:-25}"

DB_URL="${DB_URL:-jdbc:postgresql://jc-postgresql-dev:5432/jackpotchain_dev}"
REDIS_HOST="${REDIS_HOST:-jc-redis-dev}"
REDIS_PORT="${REDIS_PORT:-6379}"
RABBITMQ_HOST="${RABBITMQ_HOST:-jc-rabbitmq-dev}"
RABBITMQ_PORT="${RABBITMQ_PORT:-5672}"
RPC_URL="${RPC_URL:-http://jc-node-dev:8776}"
JAVA_OPTS_VALUE="${JAVA_OPTS_VALUE:--Xms1g -Xmx4g -XX:+UseContainerSupport}"

NGINX_TEMPLATE="${NGINX_TEMPLATE:-${REPO_ROOT}/perf/nginx/db-read-app2-round-robin.conf.template}"
RENDERED_NGINX_CONF="${RENDERED_NGINX_CONF:-/tmp/jc-nginx-rr-dev.conf}"

require_file() {
  local path="$1"
  if [ ! -f "${path}" ]; then
    echo "[ERROR] required file not found: ${path}" >&2
    exit 1
  fi
}

require_command() {
  local cmd="$1"
  if ! command -v "${cmd}" >/dev/null 2>&1; then
    echo "[ERROR] required command not found: ${cmd}" >&2
    exit 1
  fi
}

stop_and_remove() {
  local name="$1"
  docker stop "${name}" 2>/dev/null || true
  docker rm "${name}" 2>/dev/null || true
}

wait_http_ok() {
  local name="$1"
  local url="$2"
  local retries="${3:-60}"
  local sleep_seconds="${4:-2}"

  local attempt=1
  while [ "${attempt}" -le "${retries}" ]; do
    if curl -fsS "${url}" >/dev/null 2>&1; then
      echo "[OK] ${name} is ready: ${url}"
      return 0
    fi
    echo "[WAIT] ${name} not ready yet (${attempt}/${retries})"
    sleep "${sleep_seconds}"
    attempt=$((attempt + 1))
  done

  echo "[ERROR] ${name} did not become ready: ${url}" >&2
  return 1
}

render_nginx_conf() {
  sed \
    -e "s|{{BACKEND_A}}|${SPRING_A_NAME}:8080|g" \
    -e "s|{{BACKEND_B}}|${SPRING_B_NAME}:8080|g" \
    "${NGINX_TEMPLATE}" > "${RENDERED_NGINX_CONF}"
}

run_spring() {
  local name="$1"
  local host_port="$2"

  docker run -d \
    --name "${name}" \
    --network "${APP_NETWORK}" \
    --env-file "${ENV_FILE}" \
    -e SPRING_PROFILES_ACTIVE=dev \
    -e DB_URL="${DB_URL}" \
    -e REDIS_HOST="${REDIS_HOST}" \
    -e REDIS_PORT="${REDIS_PORT}" \
    -e RABBITMQ_HOST="${RABBITMQ_HOST}" \
    -e RABBITMQ_PORT="${RABBITMQ_PORT}" \
    -e JACKPOTCHAIN_RPC_URL="${RPC_URL}" \
    -e JAVA_OPTS="${JAVA_OPTS_VALUE}" \
    -e DB_POOL_MAX_SIZE="${DB_POOL_MAX_SIZE}" \
    -e DB_POOL_MIN_IDLE="${DB_POOL_MIN_IDLE}" \
    -e WALLET_ACTIVITIES_OVERLOAD_ENABLED="${OVERLOAD_ENABLED}" \
    -e WALLET_ACTIVITIES_OVERLOAD_ACTIVE_THRESHOLD_RATIO="${OVERLOAD_ACTIVE_THRESHOLD_RATIO}" \
    -e WALLET_ACTIVITIES_OVERLOAD_PENDING_THRESHOLD="${OVERLOAD_PENDING_THRESHOLD}" \
    -e WALLET_ACTIVITIES_OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO="${OVERLOAD_CLOSE_ACTIVE_THRESHOLD_RATIO}" \
    -e WALLET_ACTIVITIES_OVERLOAD_CLOSE_PENDING_THRESHOLD="${OVERLOAD_CLOSE_PENDING_THRESHOLD}" \
    -e WALLET_ACTIVITIES_OVERLOAD_MIN_OPEN_MILLIS="${OVERLOAD_MIN_OPEN_MILLIS}" \
    -e WALLET_ACTIVITIES_OVERLOAD_RETRY_AFTER_SECONDS="${OVERLOAD_RETRY_AFTER_SECONDS}" \
    -e WALLET_ACTIVITIES_CACHE_ENABLED="${WALLET_ACTIVITIES_CACHE_ENABLED}" \
    -e SPRING_CACHE_TYPE="${SPRING_CACHE_TYPE}" \
    -e WALLET_ACTIVITIES_CACHE_TTL_SECONDS="${WALLET_ACTIVITIES_CACHE_TTL_SECONDS}" \
    -e WALLET_ACTIVITIES_CACHE_LOCK_TTL_MILLIS="${WALLET_ACTIVITIES_CACHE_LOCK_TTL_MILLIS}" \
    -e WALLET_ACTIVITIES_CACHE_WAIT_TIMEOUT_MILLIS="${WALLET_ACTIVITIES_CACHE_WAIT_TIMEOUT_MILLIS}" \
    -e WALLET_ACTIVITIES_CACHE_POLL_INTERVAL_MILLIS="${WALLET_ACTIVITIES_CACHE_POLL_INTERVAL_MILLIS}" \
    -p "127.0.0.1:${host_port}:8080" \
    --memory 8g \
    --restart unless-stopped \
    "${IMAGE_NAME}"

  docker network connect "${MONITORING_NETWORK}" "${name}" >/dev/null 2>&1 || true
}

require_command docker
require_command curl
require_file "${ENV_FILE}"
require_file "${NGINX_TEMPLATE}"

echo "[STEP] stop existing perf containers"
stop_and_remove "${SINGLE_NAME}"
stop_and_remove "${SPRING_A_NAME}"
stop_and_remove "${SPRING_B_NAME}"
stop_and_remove "${NGINX_NAME}"

echo "[STEP] build backend image"
docker build -t "${IMAGE_NAME}" "${REPO_ROOT}/BE-ssatto"

echo "[STEP] render nginx config"
render_nginx_conf

echo "[STEP] start backend A"
run_spring "${SPRING_A_NAME}" "${SPRING_A_PORT}"
echo "[STEP] start backend B"
run_spring "${SPRING_B_NAME}" "${SPRING_B_PORT}"

echo "[STEP] wait for backend health"
wait_http_ok "${SPRING_A_NAME}" "http://127.0.0.1:${SPRING_A_PORT}/actuator/health"
wait_http_ok "${SPRING_B_NAME}" "http://127.0.0.1:${SPRING_B_PORT}/actuator/health"

echo "[STEP] start nginx round robin"
docker run -d \
  --name "${NGINX_NAME}" \
  --network "${APP_NETWORK}" \
  -p "127.0.0.1:${NGINX_PORT}:80" \
  -v "${RENDERED_NGINX_CONF}:/etc/nginx/conf.d/default.conf:ro" \
  --restart unless-stopped \
  "${NGINX_IMAGE}"

echo "[STEP] validate nginx config"
docker exec "${NGINX_NAME}" nginx -t
wait_http_ok "${NGINX_NAME}" "http://127.0.0.1:${NGINX_PORT}/healthz"

cat <<EOF
[DONE] backend 2-node round robin test stack is ready
- backend A: http://127.0.0.1:${SPRING_A_PORT}
- backend B: http://127.0.0.1:${SPRING_B_PORT}
- nginx rr:  http://127.0.0.1:${NGINX_PORT}
- nginx conf: ${RENDERED_NGINX_CONF}
EOF
