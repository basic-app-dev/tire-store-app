#!/usr/bin/env bash
# Shared helper for starting and stopping an individual frontend application.
set -Eeuo pipefail

FRONTEND_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${FRONTEND_DIR}/../lib/common.sh"

REPO_ROOT="$(cd "${FRONTEND_DIR}/../.." && pwd)"

frontend_app_meta() {
  local app="$1"
  case "${app}" in
    customer-web)
      APP_PKG="@tire-store/customer-web"
      APP_PORT="3000"
      APP_PATTERN="next|node|pnpm"
      APP_LABEL="Customer Web (Next.js)"
      ;;
    employee-web)
      APP_PKG="@tire-store/employee-web"
      APP_PORT="3001"
      APP_PATTERN="next|node|pnpm"
      APP_LABEL="Employee Web (Next.js)"
      ;;
    customer-mobile)
      APP_PKG="@tire-store/customer-mobile"
      APP_PORT="8081"
      APP_PATTERN="expo|metro|node|pnpm"
      APP_LABEL="Customer Mobile (Expo)"
      ;;
    employee-mobile)
      APP_PKG="@tire-store/employee-mobile"
      APP_PORT="8082"
      APP_PATTERN="expo|metro|node|pnpm"
      APP_LABEL="Employee Mobile (Expo)"
      ;;
    *)
      log_error "Unknown frontend app '${app}'. Valid apps: customer-web, employee-web, customer-mobile, employee-mobile"
      return 1
      ;;
  esac
}

frontend_start_app() {
  local app="$1"
  shift || true
  frontend_app_meta "${app}"

  local background=false
  if [ "${1:-}" = "--background" ] || [ "${1:-}" = "-b" ]; then
    background=true
    shift
  fi

  local pid_file log_file
  pid_file="$(get_pid_file "${REPO_ROOT}" "${app}")"
  log_file="$(get_log_file "${REPO_ROOT}" "${app}")"

  if ! command -v pnpm >/dev/null 2>&1; then
    log_error "pnpm is required to start ${APP_LABEL}."
    return 1
  fi

  if [ -f "${pid_file}" ]; then
    local existing_pid
    existing_pid=$(cat "${pid_file}" 2>/dev/null || true)
    if [ -n "${existing_pid}" ] && is_pid_alive "${existing_pid}" && is_process_owned "${existing_pid}" "${APP_PATTERN}"; then
      log_warn "${APP_LABEL} is already running (PID: ${existing_pid})."
      return 0
    fi
  fi

  if is_port_in_use "${APP_PORT}"; then
    local occupied_pid
    occupied_pid=$(get_port_pid "${APP_PORT}")
    log_error "Port ${APP_PORT} is occupied by PID ${occupied_pid}. Refusing to start ${APP_LABEL}."
    return 1
  fi

  if [ "${background}" = true ]; then
    log_info "Launching ${APP_LABEL} in background on port ${APP_PORT}..."
    (
      set -m
      cd "${REPO_ROOT}"
      nohup pnpm --filter "${APP_PKG}" dev "$@" > "${log_file}" 2>&1 &
      echo "$!" > "${pid_file}"
    )
    local bg_pid
    bg_pid=$(cat "${pid_file}")
    sleep 2
    if ! is_pid_alive "${bg_pid}"; then
      log_error "${APP_LABEL} failed to start. Check logs: ${log_file}"
      rm -f "${pid_file}"
      return 1
    fi
    log_success "${APP_LABEL} started in background (PID: ${bg_pid}, port ${APP_PORT})."
    log_info "Log output: tail -f ${log_file}"
  else
    log_info "Starting ${APP_LABEL} in foreground on port ${APP_PORT}..."
    cd "${REPO_ROOT}"
    exec pnpm --filter "${APP_PKG}" dev "$@"
  fi
}

frontend_stop_app() {
  local app="$1"
  frontend_app_meta "${app}"
  local pid_file
  pid_file="$(get_pid_file "${REPO_ROOT}" "${app}")"
  stop_service_process "${pid_file}" "${app}" "${APP_PATTERN}" "${APP_PORT}"
}

frontend_status_app() {
  local app="$1"
  frontend_app_meta "${app}"
  local pid_file pid=""
  pid_file="$(get_pid_file "${REPO_ROOT}" "${app}")"
  if [ -f "${pid_file}" ]; then
    pid=$(cat "${pid_file}" 2>/dev/null || true)
  fi

  if [ -n "${pid}" ] && is_pid_alive "${pid}" && is_process_owned "${pid}" "${APP_PATTERN}"; then
    if curl -sSf --connect-timeout 1 --max-time 2 "http://localhost:${APP_PORT}" >/dev/null 2>&1; then
      printf "🟢 %-23s | %-6s | %-8s | RUNNING & HEALTHY\n" "${APP_LABEL}" "${APP_PORT}" "${pid}"
    else
      printf "🟡 %-23s | %-6s | %-8s | RUNNING (STARTING / COMPILING)\n" "${APP_LABEL}" "${APP_PORT}" "${pid}"
    fi
  else
    if is_port_in_use "${APP_PORT}"; then
      local occ_pid
      occ_pid=$(get_port_pid "${APP_PORT}")
      printf "🔴 %-23s | %-6s | %-8s | PORT OCCUPIED BY UNKNOWN PROCESS\n" "${APP_LABEL}" "${APP_PORT}" "${occ_pid}"
    else
      printf "⚪ %-23s | %-6s | %-8s | STOPPED\n" "${APP_LABEL}" "${APP_PORT}" "-"
    fi
  fi
}
