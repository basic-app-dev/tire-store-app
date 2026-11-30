#!/usr/bin/env bash
set -euo pipefail

ENV="${1:-local}"
case "${ENV}" in
  local) CONTEXT="kind-tire-store-local"; NAMESPACE="tire-store" ;;
  staging) CONTEXT="${KUBE_CONTEXT:-}"; NAMESPACE="tire-store-staging" ;;
  production) CONTEXT="${KUBE_CONTEXT:-}"; NAMESPACE="tire-store-prod" ;;
  *)
    echo "Usage: $0 [local|staging|production]" >&2
    exit 1
    ;;
esac

echo "==> Kubernetes Status for '${ENV}' in namespace '${NAMESPACE}':"
echo ""
echo "--- Deployments ---"
kubectl get deployments -n "${NAMESPACE}" --context "${CONTEXT}" -o wide
echo ""
echo "--- Pods ---"
kubectl get pods -n "${NAMESPACE}" --context "${CONTEXT}" -o wide
echo ""
echo "--- Services ---"
kubectl get svc -n "${NAMESPACE}" --context "${CONTEXT}" -o wide
