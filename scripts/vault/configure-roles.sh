
#!/usr/bin/env bash

set -Eeuo pipefail

# CONFIGURATION

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REMOTE_SCRIPT="$SCRIPT_DIR/configure-roles-remote.sh"

ENVIRONMENT=""
KUBE_CONTEXT=""
APP_NAMESPACE="tire-store"
VAULT_NAMESPACE="vault"
VAULT_POD="vault-0"
DRY_RUN=false
CONFIRM_PRODUCTION=false

SERVICES=(
    appointment
    automotive-operations
    automotive-product
    identity-access
    notification
    store-management
    vehicle-product
    vehicle-sales
)

# USAGE

usage() {
    cat <<EOF
Vault Kubernetes Role Provisioner

Usage:
  ./scripts/vault/configure-roles.sh --env local --context kind-tire-store-local

Options:
  --env ENVIRONMENT
  --context CONTEXT
  --namespace NAMESPACE
  --vault-namespace NAME
  --vault-pod POD
  --dry-run
  --confirm-production
  --help
EOF
}

# ARGUMENT PARSING

while [[ $# -gt 0 ]]; do
    case "$1" in
        --env)
            ENVIRONMENT="${2:?Missing environment}"
            shift 2
            ;;
        --context)
            KUBE_CONTEXT="${2:?Missing context}"
            shift 2
            ;;
        --namespace)
            APP_NAMESPACE="${2:?Missing namespace}"
            shift 2
            ;;
        --vault-namespace)
            VAULT_NAMESPACE="${2:?Missing Vault namespace}"
            shift 2
            ;;
        --vault-pod)
            VAULT_POD="${2:?Missing Vault pod}"
            shift 2
            ;;
        --dry-run)
            DRY_RUN=true
            shift
            ;;
        --confirm-production)
            CONFIRM_PRODUCTION=true
            shift
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

# VALIDATION

case "$ENVIRONMENT" in
    local|staging|production)
        ;;
    *)
        echo "ERROR: Invalid environment." >&2
        exit 1
        ;;
esac

if [[ -z "$KUBE_CONTEXT" ]]; then
    echo "ERROR: Kubernetes context required." >&2
    exit 1
fi

if [[ "$ENVIRONMENT" == "production" && "$CONFIRM_PRODUCTION" != true ]]; then
    echo "ERROR: Production requires --confirm-production." >&2
    exit 1
fi

if [[ ! -f "$REMOTE_SCRIPT" ]]; then
    echo "ERROR: Remote script not found: $REMOTE_SCRIPT" >&2
    exit 1
fi

if ! command -v kubectl >/dev/null 2>&1; then
    echo "ERROR: kubectl is required." >&2
    exit 1
fi

# ENVIRONMENT CONFIGURATION

if [[ "$ENVIRONMENT" != "local" ]]; then
    echo "ERROR: Only local Vault configuration is currently configured."
    echo "Staging and production must have their own Vault endpoint and CA."
    exit 1
fi

VAULT_ADDR="https://vault-0.vault-internal.vault.svc.cluster.local:8200"
VAULT_CACERT="/vault/userconfig/vault-tls/ca.crt"

# DISPLAY CONFIGURATION

echo "========================================"
echo "VAULT ROLE PROVISIONING"
echo "========================================"
echo "Environment:           $ENVIRONMENT"
echo "Kubernetes Context:    $KUBE_CONTEXT"
echo "Application Namespace: $APP_NAMESPACE"
echo "Vault Namespace:       $VAULT_NAMESPACE"
echo "Vault Pod:             $VAULT_POD"
echo "Dry Run:               $DRY_RUN"
echo "========================================"

# KUBERNETES VALIDATION

echo ""
echo "===== VALIDATING KUBERNETES ====="

kubectl --context "$KUBE_CONTEXT" \
    get pod "$VAULT_POD" \
    -n "$VAULT_NAMESPACE" >/dev/null

VAULT_PHASE=$(
    kubectl --context "$KUBE_CONTEXT" \
        get pod "$VAULT_POD" \
        -n "$VAULT_NAMESPACE" \
        -o jsonpath='{.status.phase}'
)

if [[ "$VAULT_PHASE" != "Running" ]]; then
    echo "ERROR: Vault pod is not running."
    exit 1
fi

for service in "${SERVICES[@]}"; do
    kubectl --context "$KUBE_CONTEXT" \
        get serviceaccount "$service" \
        -n "$APP_NAMESPACE" >/dev/null

    echo "PASS: ServiceAccount $service"
done

echo "PASS: Vault and all ServiceAccounts found."

# DRY RUN

if [[ "$DRY_RUN" == true ]]; then
    echo ""
    echo "DRY RUN: No Vault roles modified."

    for service in "${SERVICES[@]}"; do
        if [[ "$service" == "identity-access" ]]; then
            echo "$service -> identity-access-db,biscuit-signer"
        else
            echo "$service -> ${service}-db"
        fi
    done

    exit 0
fi

# PROVISIONING TOKEN

if [[ ! -t 0 ]]; then
    echo "ERROR: Interactive terminal required."
    exit 1
fi

echo ""
read -r -s -p "Enter Vault provisioning token: " VAULT_TOKEN
printf '\n'

if [[ -z "$VAULT_TOKEN" ]]; then
    echo "ERROR: Empty provisioning token."
    exit 1
fi

trap 'unset VAULT_TOKEN' EXIT

# EXECUTE REMOTE SCRIPT

echo ""
echo "===== CONNECTING TO VAULT ====="

{
    printf '%s\n' "$VAULT_TOKEN"
    cat "$REMOTE_SCRIPT"
} | kubectl --context "$KUBE_CONTEXT" \
    exec -i \
    -n "$VAULT_NAMESPACE" \
    "$VAULT_POD" \
    -- sh -c '
        IFS= read -r VAULT_TOKEN || exit 1
        export VAULT_TOKEN
        export VAULT_ADDR="$1"
        export VAULT_CACERT="$2"
        shift 2
        exec sh -s -- "$@"
    ' vault-remote "$VAULT_ADDR" "$VAULT_CACERT" "$APP_NAMESPACE"

echo ""
echo "========================================"
echo "SUCCESS: $ENVIRONMENT ROLES CONFIGURED"
echo "========================================"