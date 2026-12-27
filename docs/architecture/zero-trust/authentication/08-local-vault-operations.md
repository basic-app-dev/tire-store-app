# Local Vault Operations

## 1. Architecture

- Platform: Kubernetes (Kind)
- Context: kind-tire-store-local
- Namespace: vault
- Helm release: vault
- Vault version: 2.0.2
- Helm chart: 0.33.0
- Storage: Integrated Raft
- Replicas: 1
- Seal mechanism: Shamir
- TLS: Enabled
- Persistent storage: 2Gi PVC

## 2. Access Vault

kubectl exec -it vault-0 -n vault -- sh

Inside the container:

export VAULT_ADDR=https://vault-0.vault-internal.vault.svc.cluster.local:8200

export VAULT_CACERT=/vault/userconfig/vault-tls/ca.crt

## 3. Check Vault Status

vault status

vault operator raft list-peers

## 4. Unseal Vault

Vault uses Shamir sealing.

After a restart, provide three valid unseal shares:

vault operator unseal

Repeat until the threshold is reached.

Never store unseal shares in Git.

## 5. Kubernetes Authentication

Application services authenticate using Kubernetes ServiceAccounts.

Each service has an individual Vault Kubernetes role.

Token TTL: 15 minutes
Maximum TTL: 1 hour

Application roles are provisioned using:

./scripts/vault/configure-roles.sh \
  --env local \
  --context kind-tire-store-local

## 6. Backup

Create a snapshot:

./scripts/vault/backup-local.sh

Snapshots are stored in:

backups/vault/local/

Backups must remain outside Git.

## 7. Recovery

Pod recovery:

kubectl delete pod vault-0 -n vault

Wait for StatefulSet recreation.

Check status:

kubectl exec vault-0 -n vault -- sh -c '
  export VAULT_ADDR=https://vault-0.vault-internal.vault.svc.cluster.local:8200
  export VAULT_CACERT=/vault/userconfig/vault-tls/ca.crt
  vault status
'

Unseal using three valid Shamir shares if necessary.

For persistent-volume loss, follow the documented
Raft snapshot restoration procedure.

## 8. Helm Management

Inspect:

helm status vault -n vault

Upgrade:

helm upgrade vault hashicorp/vault \
  --version 0.33.0 \
  --namespace vault \
  --values infra/vault/helm/values-local.yaml

## 9. Security Rules

- Never commit root tokens.
- Never commit unseal shares.
- Never commit database credentials.
- Never share Vault snapshots publicly.
- Applications use Kubernetes authentication.
- Applications receive service-specific policies.
- Cross-service secret access must remain denied.
