#!/usr/bin/env bash
set -euo pipefail

SPRING_A_NAME="${SPRING_A_NAME:-jc-spring-dev-a}"
SPRING_B_NAME="${SPRING_B_NAME:-jc-spring-dev-b}"
NGINX_NAME="${NGINX_NAME:-jc-nginx-rr-dev}"
RENDERED_NGINX_CONF="${RENDERED_NGINX_CONF:-/tmp/jc-nginx-rr-dev.conf}"

stop_and_remove() {
  local name="$1"
  docker stop "${name}" 2>/dev/null || true
  docker rm "${name}" 2>/dev/null || true
}

stop_and_remove "${NGINX_NAME}"
stop_and_remove "${SPRING_A_NAME}"
stop_and_remove "${SPRING_B_NAME}"
rm -f "${RENDERED_NGINX_CONF}"

echo "[DONE] removed round robin test containers and nginx temp config"
