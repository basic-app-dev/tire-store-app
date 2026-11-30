#!/usr/bin/env bash
set -euo pipefail

ENV="local"
if [ $# -ge 1 ] && { [ "$1" = "local" ] || [ "$1" = "staging" ] || [ "$1" = "production" ]; }; then
  ENV="$1"
  shift
fi

case "${ENV}" in
  local) CONTEXT="kind-tire-store-local"; NAMESPACE="tire-store" ;;
  staging) CONTEXT="${KUBE_CONTEXT:-}"; NAMESPACE="tire-store-staging" ;;
  production) CONTEXT="${KUBE_CONTEXT:-}"; NAMESPACE="tire-store-prod" ;;
esac

if [ $# -lt 1 ]; then
  echo "Usage: $0 [local|staging|production] <service-name> [kubectl logs flags...]"
  echo "Available targets: automotive-operations, automotive-product, vehicle-sales, vehicle-product, notification, identity-access, store-management, customer-web, employee-web"
  exit 1
fi

SERVICE="$1"
shift

kubectl logs "deployment/${SERVICE}" -n "${NAMESPACE}" --context "${CONTEXT}" "$@"
