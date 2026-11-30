#!/usr/bin/env bash
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/_app_control.sh"

APPS=("customer-web" "employee-web" "customer-mobile" "employee-mobile")
FAILED=()
for app in "${APPS[@]}"; do
  if ! frontend_start_app "${app}" --background; then
    FAILED+=("${app}")
  fi
done

if [ ${#FAILED[@]} -gt 0 ]; then
  log_error "Failed to start frontend app(s): ${FAILED[*]}"
  exit 1
fi
log_success "All 4 frontend development servers started."
