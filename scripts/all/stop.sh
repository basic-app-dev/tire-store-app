#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/../lib/common.sh"

SERVICES=(
  "automotive-operations"
  "automotive-product"
  "vehicle-sales"
  "vehicle-product"
  "notification"
  "identity-access"
  "store-management"
)

echo "=============================================================="
echo "🛑 Stopping Full Tire Store Platform"
echo "=============================================================="

# Stop all 4 frontend apps
"${SCRIPT_DIR}/../frontend/stop-all.sh"

# Stop 7 microservices
for SVC in "${SERVICES[@]}"; do
  "${SCRIPT_DIR}/../${SVC}/stop.sh"
done

echo "=============================================================="
log_success "All owned application processes stopped."

