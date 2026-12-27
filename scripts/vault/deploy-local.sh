#!/usr/bin/env bash

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

CHART_VERSION="0.33.0"
RELEASE_NAME="vault"
NAMESPACE="vault"

echo "Deploying HashiCorp Vault..."

helm upgrade --install "$RELEASE_NAME" hashicorp/vault \
  --namespace "$NAMESPACE" \
  --create-namespace \
  --version "$CHART_VERSION" \
  --values "$ROOT_DIR/infra/vault/helm/values-local.yaml" \
  --wait \
  --timeout 5m

echo "Vault deployment completed."