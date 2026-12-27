#!/usr/bin/env bash

set -Eeuo pipefail
umask 077

# CONFIGURATION

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

KUBE_CONTEXT="kind-tire-store-local"
VAULT_NAMESPACE="vault"
VAULT_POD="vault-0"

BACKUP_DIR="$PROJECT_ROOT/backups/vault/local"
TIMESTAMP="$(date +%Y%m%d-%H%M%S)"
SNAPSHOT="vault-local-${TIMESTAMP}.snap"

REMOTE_PATH="/tmp/${SNAPSHOT}"
LOCAL_PATH="$BACKUP_DIR/$SNAPSHOT"

VAULT_ADDR="https://vault-0.vault-internal.vault.svc.cluster.local:8200"
VAULT_CACERT="/vault/userconfig/vault-tls/ca.crt"

# CLEANUP

cleanup() {
    kubectl --context "$KUBE_CONTEXT" \
        exec "$VAULT_POD" -n "$VAULT_NAMESPACE" -- \
        rm -f "$REMOTE_PATH" >/dev/null 2>&1 || true

    unset VAULT_TOKEN
}

# VALIDATION

for command in kubectl shasum awk; do
    command -v "$command" >/dev/null || {
        echo "ERROR: Missing dependency: $command"
        exit 1
    }
done

kubectl --context "$KUBE_CONTEXT" \
    get pod "$VAULT_POD" -n "$VAULT_NAMESPACE" >/dev/null

mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

read -r -s -p "Vault snapshot token: " VAULT_TOKEN
printf '\n'

if [[ -z "$VAULT_TOKEN" ]]; then
    echo "ERROR: Empty Vault token."
    exit 1
fi

trap cleanup EXIT

# CREATE SNAPSHOT

echo ""
echo "===== CREATING VAULT SNAPSHOT ====="

REMOTE_CHECKSUM=$(
    printf '%s\n' "$VAULT_TOKEN" |
    kubectl --context "$KUBE_CONTEXT" \
        exec -i -n "$VAULT_NAMESPACE" "$VAULT_POD" -- \
        sh -c '
            IFS= read -r VAULT_TOKEN
            export VAULT_TOKEN
            export VAULT_ADDR="$1"
            export VAULT_CACERT="$2"

            vault operator raft snapshot save "$3"

            sha256sum "$3" | awk "{print \$1}"
        ' sh "$VAULT_ADDR" "$VAULT_CACERT" "$REMOTE_PATH"
)

unset VAULT_TOKEN

if [[ ! "$REMOTE_CHECKSUM" =~ ^[a-fA-F0-9]{64}$ ]]; then
    echo "ERROR: Invalid remote checksum."
    exit 1
fi

# COPY SNAPSHOT

echo ""
echo "===== COPYING SNAPSHOT ====="

kubectl --context "$KUBE_CONTEXT" \
    cp "$VAULT_NAMESPACE/$VAULT_POD:$REMOTE_PATH" "$LOCAL_PATH"

chmod 600 "$LOCAL_PATH"

# VERIFY CHECKSUM

echo ""
echo "===== VERIFYING CHECKSUM ====="

LOCAL_CHECKSUM=$(shasum -a 256 "$LOCAL_PATH" | awk '{print $1}')

echo "Remote: $REMOTE_CHECKSUM"
echo "Local:  $LOCAL_CHECKSUM"

if [[ "$REMOTE_CHECKSUM" != "$LOCAL_CHECKSUM" ]]; then
    echo "ERROR: Snapshot checksum mismatch."
    rm -f "$LOCAL_PATH"
    exit 1
fi

echo "PASS: Snapshot integrity verified."

# INSPECT SNAPSHOT

echo ""
echo "===== INSPECTING SNAPSHOT ====="

kubectl --context "$KUBE_CONTEXT" \
    exec "$VAULT_POD" -n "$VAULT_NAMESPACE" -- \
    vault operator raft snapshot inspect "$REMOTE_PATH"

# SUCCESS

echo ""
echo "========================================"
echo "VAULT BACKUP COMPLETED"
echo "========================================"
echo "Snapshot: $LOCAL_PATH"
echo "SHA-256:  $LOCAL_CHECKSUM"
echo "========================================"