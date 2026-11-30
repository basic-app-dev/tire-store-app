#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/../lib/common.sh"

REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

if [ $# -lt 1 ]; then
  log_error "Usage: $0 <service-name|customer-web|employee-web|frontend>"
  exit 1
fi

TARGET="$1"

run_docker() {
  if groups | grep -qw docker; then
    docker "$@"
  else
    sg docker -c "docker $*" 2>/dev/null || docker "$@"
  fi
}

build_web_app() {
  local app="$1"
  local img="tire-store/${app}:local"
  log_info "Building Next.js container image: ${img}..."
  cd "${REPO_ROOT}"
  run_docker build -f "apps/${app}/Dockerfile" -t "${img}" .
  log_success "Built ${img} successfully."
}

case "${TARGET}" in
  customer-web|employee-web)
    build_web_app "${TARGET}"
    ;;
  frontend)
    build_web_app "customer-web"
    build_web_app "employee-web"
    ;;
  *)
    SVC_DIR="${REPO_ROOT}/backend/services/${TARGET}"
    if [ ! -d "${SVC_DIR}" ]; then
      log_error "Target '${TARGET}' does not exist under backend/services/ or frontend web apps."
      exit 1
    fi
    log_info "Building Spring Boot container image: tire-store/${TARGET}:latest..."
    cd "${SVC_DIR}"
    run_docker build -t "tire-store/${TARGET}:latest" .
    log_success "Built tire-store/${TARGET}:latest successfully."
    ;;
esac
