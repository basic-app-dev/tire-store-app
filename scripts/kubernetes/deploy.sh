#!/usr/bin/env bash
set -euo pipefail

ENV="${1:-local}"
TARGET="${2:-all}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"

case "${ENV}" in
  local)
    CONTEXT="kind-tire-store-local"
    NAMESPACE="tire-store"
    ;;
  staging)
    CONTEXT="${KUBE_CONTEXT:-}"
    NAMESPACE="tire-store-staging"
    ;;
  production)
    echo "Refusing autonomous production deployment. Explicit owner authorization and target KUBE_CONTEXT are required." >&2
    exit 1
    ;;
  *)
    echo "Usage: $0 <local|staging|production> [all|customer-web|employee-web|<service>]" >&2
    exit 1
    ;;
esac

if [ -z "${CONTEXT}" ]; then
  echo "Error: KUBE_CONTEXT must be set for '${ENV}'." >&2
  exit 1
fi

OVERLAY_DIR="infra/kubernetes/overlays/${ENV}"
cd "${ROOT_DIR}"

if ! kubectl config get-contexts "${CONTEXT}" >/dev/null 2>&1; then
  echo "Error: Kubernetes context '${CONTEXT}' not found." >&2
  exit 1
fi

if [ "${TARGET}" = "all" ]; then
  echo "==> Deploying full '${ENV}' overlay to context '${CONTEXT}' (namespace '${NAMESPACE}')..."
  kubectl apply -k "${OVERLAY_DIR}" --context "${CONTEXT}"
  "${SCRIPT_DIR}/rollout.sh"
elif [ "${TARGET}" = "customer-web" ] || [ "${TARGET}" = "employee-web" ]; then
  echo "==> Deploying frontend '${TARGET}' in '${ENV}' (context '${CONTEXT}', namespace '${NAMESPACE}')..."
  kubectl apply -k "infra/kubernetes/base/frontend/${TARGET}" -n "${NAMESPACE}" --context "${CONTEXT}"
  kubectl rollout status "deployment/${TARGET}" -n "${NAMESPACE}" --context "${CONTEXT}" --timeout=180s
else
  echo "Error: Unsupported target '${TARGET}'. Use 'all', 'customer-web', or 'employee-web'." >&2
  exit 1
fi
