#!/usr/bin/env bash
set -euo pipefail

ENV="${1:-local}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"

case "${ENV}" in
  local|staging|production) ;;
  *)
    echo "Usage: $0 <local|staging|production>" >&2
    exit 1
    ;;
esac

OVERLAY_DIR="${ROOT_DIR}/infra/kubernetes/overlays/${ENV}"
echo "==> Rendering Kustomize manifests for '${ENV}' (${OVERLAY_DIR})..."
kubectl kustomize "${OVERLAY_DIR}" >/dev/null
echo "==> Validated '${ENV}' Kustomize manifests successfully."
