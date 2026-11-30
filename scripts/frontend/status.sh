#!/usr/bin/env bash
set -Eeuo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/_app_control.sh"

echo "=============================================================="
echo "📊 Tire Store Frontend Applications — Status"
echo "=============================================================="
printf "%-25s | %-6s | %-8s | %s\n" "APPLICATION" "PORT" "PID" "STATUS"
echo "--------------------------+--------+----------+---------------------------------"
for app in "customer-web" "employee-web" "customer-mobile" "employee-mobile"; do
  frontend_status_app "${app}"
done
echo "=============================================================="
