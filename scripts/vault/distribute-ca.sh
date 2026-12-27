#!/bin/sh

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROJECT_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd)

export PROJECT_ROOT

. "$SCRIPT_DIR/lib/discover-services.sh"
. "$SCRIPT_DIR/lib/validate-ca.sh"

ENVIRONMENT=""
MODE=""
SELECTION=""
DRY_RUN=false

usage() {
    cat <<EOF
Vault CA Distribution

Usage:
  ./scripts/vault/distribute-ca.sh --env local --list
  ./scripts/vault/distribute-ca.sh --env local --validate-ca
  ./scripts/vault/distribute-ca.sh --env local --services identity-access,notification
  ./scripts/vault/distribute-ca.sh --env local --all
  ./scripts/vault/distribute-ca.sh --env staging --all --dry-run
  ./scripts/vault/distribute-ca.sh --env production --all --dry-run

Options:
  --env ENVIRONMENT     local, staging, production
  --list                List backend services
  --validate-ca         Validate selected CA
  --services LIST       Select backend services
  --all                 Select all backend services
  --dry-run             Preview without modifying files
  --help                Show help
EOF
}

validate_environment() {
    case "$ENVIRONMENT" in
        local|staging|production)
            ;;
        *)
            echo "ERROR: Invalid or missing environment." >&2
            exit 1
            ;;
    esac

    OVERLAY_DIR="$PROJECT_ROOT/infra/kubernetes/overlays/$ENVIRONMENT"
    CA_SOURCE="$PROJECT_ROOT/infra/vault/certs/$ENVIRONMENT/ca.crt"
    CA_DEST="$OVERLAY_DIR/vault-ca/ca.crt"
    PATCH_FILE="$OVERLAY_DIR/vault-ca/patches/selected-services.yaml"
}

validate_selection() {
    available_services=$(discover_services)

    old_ifs=$IFS
    IFS=,
    set -f
    set -- $1
    IFS=$old_ifs

    if [ "$#" -eq 0 ]; then
        echo "ERROR: Empty service selection." >&2
        set +f
        return 1
    fi

    for service do
        if [ -z "$service" ] ||
            ! printf '%s\n' "$available_services" |
                grep -Fxq "$service"; then
            echo "ERROR: Invalid service: $service" >&2
            set +f
            return 1
        fi
    done

    set +f
}

synchronize_ca() {
    mkdir -p "$(dirname "$CA_DEST")"

    if cmp -s "$CA_SOURCE" "$CA_DEST" 2>/dev/null; then
        echo "CA distribution copy is already up to date."
        return 0
    fi

    if [ "$DRY_RUN" = true ]; then
        echo "DRY RUN: Would synchronize $CA_SOURCE"
        return 0
    fi

    cp "$CA_SOURCE" "$CA_DEST"
    chmod 644 "$CA_DEST"

    echo "CA synchronized for $ENVIRONMENT."
}

generate_patches() {
    selected_services=$1

    if [ "$DRY_RUN" = true ]; then
        echo "DRY RUN: Would generate patches for:"
        printf '%s\n' "$selected_services"
        return 0
    fi

    mkdir -p "$(dirname "$PATCH_FILE")"

    temp_file=$(mktemp "${PATCH_FILE}.XXXXXX")
    trap 'rm -f "$temp_file"' EXIT HUP INT TERM

    for service in $selected_services; do
        cat >> "$temp_file" <<EOF
apiVersion: apps/v1
kind: Deployment
metadata:
  name: $service
spec:
  template:
    spec:
      containers:
        - name: $service
          volumeMounts:
            - name: vault-ca
              mountPath: /etc/tire-store/vault-ca
              readOnly: true
      volumes:
        - name: vault-ca
          configMap:
            name: vault-ca
---
EOF
    done

    mv "$temp_file" "$PATCH_FILE"
    trap - EXIT HUP INT TERM

    echo "Generated patches for $ENVIRONMENT."
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --env)
            [ "$#" -ge 2 ] || {
                echo "ERROR: --env requires a value." >&2
                exit 1
            }
            ENVIRONMENT=$2
            shift
            ;;
        --list|--validate-ca|--all)
            [ -z "$MODE" ] || {
                echo "ERROR: Specify only one operation." >&2
                exit 1
            }
            MODE=${1#--}
            ;;
        --services)
            [ "$#" -ge 2 ] || {
                echo "ERROR: --services requires a list." >&2
                exit 1
            }
            [ -z "$MODE" ] || exit 1
            MODE=services
            SELECTION=$2
            shift
            ;;
        --dry-run)
            DRY_RUN=true
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: Unknown option: $1" >&2
            usage
            exit 1
            ;;
    esac
    shift
done

validate_environment

if [ -z "$MODE" ]; then
    echo "ERROR: Specify an operation." >&2
    usage
    exit 1
fi

case "$MODE" in
    list)
        discover_services
        exit 0
        ;;
    validate-ca)
        validate_ca
        exit 0
        ;;
    all)
        validate_ca
        selected=$(discover_services)
        ;;
    services)
        validate_ca
        validate_selection "$SELECTION"
        selected=$(printf '%s\n' "$SELECTION" | tr ',' ' ')
        ;;
esac

echo "===== ENVIRONMENT: $ENVIRONMENT ====="
printf '%s\n' "$selected"

synchronize_ca
generate_patches "$selected"

if [ "$DRY_RUN" = true ]; then
    echo "DRY RUN: No files modified."
fi