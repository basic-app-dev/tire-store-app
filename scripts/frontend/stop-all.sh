#!/usr/bin/env bash
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/_app_control.sh"

APPS=("customer-web" "employee-web" "customer-mobile" "employee-mobile")
for app in "${APPS[@]}"; do
  frontend_stop_app "${app}"
done
log_success "All owned frontend processes stopped."
