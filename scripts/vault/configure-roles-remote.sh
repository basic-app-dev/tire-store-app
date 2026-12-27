
#!/bin/sh

set -eu

# CONFIGURATION

APP_NAMESPACE="${1:?Application namespace required}"

export VAULT_ADDR="${VAULT_ADDR:-https://vault-0.vault-internal.vault.svc.cluster.local:8200}"
export VAULT_CACERT="${VAULT_CACERT:-/vault/userconfig/vault-tls/ca.crt}"

SERVICES="
appointment
automotive-operations
automotive-product
identity-access
notification
store-management
vehicle-product
vehicle-sales
"

# TOKEN PERMISSION VALIDATION

echo "===== VALIDATING PROVISIONING TOKEN ====="

role_collection_caps=$(vault token capabilities auth/kubernetes/role)
role_caps=$(vault token capabilities auth/kubernetes/role/identity-access)
policy_caps=$(vault token capabilities sys/policies/acl/identity-access-db)
secret_caps=$(vault token capabilities secret/data/identity-access/database)

has_capability() {
    printf '%s\n' "$1" |
        tr ',' ' ' |
        grep -Eq "(^|[[:space:]])$2([[:space:]]|$)"
}

if ! has_capability "$role_collection_caps" list; then
    echo "ERROR: Missing role-list permission."
    exit 1
fi

for capability in create read update; do
    if ! has_capability "$role_caps" "$capability"; then
        echo "ERROR: Missing role permission: $capability"
        exit 1
    fi
done

if ! printf '%s\n' "$policy_caps" | grep -Eq '(^|[[:space:],])deny([[:space:],]|$)'; then
    echo "ERROR: Provisioner unexpectedly has ACL policy access."
    exit 1
fi

if ! printf '%s\n' "$secret_caps" | grep -Eq '(^|[[:space:],])deny([[:space:],]|$)'; then
    echo "ERROR: Provisioner unexpectedly has database secret access."
    exit 1
fi

echo "PASS: Kubernetes role management permissions."
echo "PASS: ACL policy management denied."
echo "PASS: Application database access denied."

# ROLE PROVISIONING

echo ""
echo "===== CONFIGURING KUBERNETES ROLES ====="

for service in $SERVICES; do

    if [ "$service" = "identity-access" ]; then
        policies="identity-access-db,biscuit-signer"
    else
        policies="${service}-db"
    fi

    echo ""
    echo "Configuring role: $service"
    echo "Policies: $policies"

    vault write "auth/kubernetes/role/$service" \
        bound_service_account_names="$service" \
        bound_service_account_namespaces="$APP_NAMESPACE" \
        audience="vault" \
        token_policies="$policies" \
        token_ttl="15m" \
        token_max_ttl="1h"

    echo "PASS: $service"
done

echo ""
echo "===== VAULT ROLE PROVISIONING COMPLETE ====="