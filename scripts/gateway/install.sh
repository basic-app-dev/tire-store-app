#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"

CLUSTER_NAME="tire-store-local"
EXPECTED_CONTEXT="kind-${CLUSTER_NAME}"
NAMESPACE="ingress-apisix"

GATEWAY_API_VERSION="v1.2.1"
GATEWAY_API_URL="https://github.com/kubernetes-sigs/gateway-api/releases/download/${GATEWAY_API_VERSION}/standard-install.yaml"

CHART_VERSION="3.1.0"
VALUES_FILE="${ROOT_DIR}/infra/apisix/helm/values-local.yaml"

PLUGINS_DIR="${ROOT_DIR}/infra/apisix/plugins"
PLUGIN_CONFIGMAP_PREFIX="apisix"
PLUGIN_MOUNT_DIR="/opts/custom_plugins/apisix/plugins"

CUSTOM_PLUGINS=(
  "edge-authentication"
  "edge-header-sanitization"
)

# Ensure Docker group if necessary
if ! docker info >/dev/null 2>&1; then
  if [[ "$(uname -s)" == "Linux" ]] &&
     command -v newgrp >/dev/null 2>&1 &&
     [[ "${DOCKER_GROUP_RETRY:-0}" != "1" ]]; then

    export DOCKER_GROUP_RETRY=1

    exec newgrp docker <<EOF
bash "${SCRIPT_DIR}/$(basename "$0")"
EOF
  else
    echo "Error: Docker is unavailable. Ensure Docker is running and accessible." >&2
    exit 1
  fi
fi

cd "${ROOT_DIR}"

# 1. Validate required configuration files
echo "==> Validating APISIX configuration files..."

if [[ ! -s "${VALUES_FILE}" ]]; then
  echo "Error: Helm values file is missing or empty: ${VALUES_FILE}" >&2
  exit 1
fi

for plugin in "${CUSTOM_PLUGINS[@]}"; do
  plugin_file="${PLUGINS_DIR}/${plugin}.lua"

  if [[ ! -s "${plugin_file}" ]]; then
    echo "Error: Custom plugin is missing or empty: ${plugin_file}" >&2
    exit 1
  fi

  echo "--> Plugin source verified: ${plugin}.lua"
done

# 2. Verify Kubernetes context
echo "==> Verifying Kubernetes context..."

CURRENT_CONTEXT="$(kubectl config current-context 2>/dev/null || true)"

if [[ "${CURRENT_CONTEXT}" != "${EXPECTED_CONTEXT}" ]]; then
  echo "Error: Current context is '${CURRENT_CONTEXT}'." >&2
  echo "This script only operates on '${EXPECTED_CONTEXT}'." >&2
  exit 1
fi

echo "==> Checking kind cluster nodes..."

kubectl get nodes \
  --context "${EXPECTED_CONTEXT}"

kubectl wait \
  --for=condition=Ready \
  nodes --all \
  --context "${EXPECTED_CONTEXT}" \
  --timeout=180s

# 3. Install or verify Gateway API CRDs
echo "==> Ensuring Gateway API standard CRDs (${GATEWAY_API_VERSION}) are installed..."

if ! kubectl get crd \
  gatewayclasses.gateway.networking.k8s.io \
  gateways.gateway.networking.k8s.io \
  httproutes.gateway.networking.k8s.io \
  --context "${EXPECTED_CONTEXT}" >/dev/null 2>&1; then

  echo "--> Installing Gateway API standard CRDs from ${GATEWAY_API_URL}..."

  kubectl apply \
    -f "${GATEWAY_API_URL}" \
    --context "${EXPECTED_CONTEXT}"
else
  echo "--> Gateway API CRDs already present."
fi

kubectl wait \
  --for=condition=Established \
  crd/gatewayclasses.gateway.networking.k8s.io \
  crd/gateways.gateway.networking.k8s.io \
  crd/httproutes.gateway.networking.k8s.io \
  --context "${EXPECTED_CONTEXT}" \
  --timeout=120s

# 4. Ensure ingress-apisix namespace exists
echo "==> Ensuring namespace '${NAMESPACE}' exists..."

if ! kubectl get namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}" >/dev/null 2>&1; then

  kubectl create namespace "${NAMESPACE}" \
    --context "${EXPECTED_CONTEXT}"
fi

# 5. Provision APISIX custom plugin ConfigMaps
echo "==> Provisioning APISIX custom plugins..."

for plugin in "${CUSTOM_PLUGINS[@]}"; do
  configmap_name="${PLUGIN_CONFIGMAP_PREFIX}-${plugin}"
  plugin_file="${PLUGINS_DIR}/${plugin}.lua"

  echo "--> Provisioning ConfigMap: ${configmap_name}"

  kubectl create configmap "${configmap_name}" \
    --namespace "${NAMESPACE}" \
    --context "${EXPECTED_CONTEXT}" \
    --from-file="${plugin}.lua=${plugin_file}" \
    --dry-run=client \
    -o yaml |
  kubectl apply \
    --context "${EXPECTED_CONTEXT}" \
    -f -

  echo "--> ConfigMap provisioned: ${configmap_name}"
done

echo "--> All custom plugin ConfigMaps provisioned successfully."

# 6. Add and update APISIX Helm repository
echo "==> Updating Helm repository..."

helm repo add apisix \
  https://charts.apiseven.com \
  --force-update >/dev/null

helm repo update apisix >/dev/null

# 7. Install or upgrade APISIX and Ingress Controller
echo "==> Installing Apache APISIX Helm release (chart version: ${CHART_VERSION}) in '${NAMESPACE}'..."

helm upgrade --install apisix apisix/apisix \
  --version "${CHART_VERSION}" \
  --namespace "${NAMESPACE}" \
  --kube-context "${EXPECTED_CONTEXT}" \
  -f "${VALUES_FILE}"

# 8. Wait for APISIX gateway readiness
echo "==> Awaiting readiness of APISIX gateway data-plane..."

kubectl rollout status deployment/apisix \
  --namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}" \
  --timeout=180s

# 9. Initialize APISIX etcd schema prefixes
echo "==> Initializing APISIX etcd schema prefixes..."

if ! kubectl exec deployment/apisix \
  --namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}" \
  -- apisix init_etcd; then

  echo "Warning: APISIX etcd initialization returned a non-zero exit code." >&2
  echo "Continuing with rollout and readiness verification." >&2
fi

# 10. Restart APISIX to synchronize etcd and custom plugins
# ConfigMap files mounted using subPath do not receive live updates.
echo "==> Restarting APISIX data-plane..."

kubectl rollout restart deployment/apisix \
  --namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}"

kubectl rollout status deployment/apisix \
  --namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}" \
  --timeout=180s

# 11. Verify custom plugin files and registration configuration
echo "==> Verifying custom plugin configuration..."

for plugin in "${CUSTOM_PLUGINS[@]}"; do
  echo "--> Verifying plugin: ${plugin}"

  # Verify that the mounted Lua file exists and is nonempty.
  kubectl exec deployment/apisix \
    --namespace "${NAMESPACE}" \
    --context "${EXPECTED_CONTEXT}" \
    -- test -s "${PLUGIN_MOUNT_DIR}/${plugin}.lua"

  # Verify that the plugin is registered in APISIX configuration.
  kubectl exec deployment/apisix \
    --namespace "${NAMESPACE}" \
    --context "${EXPECTED_CONTEXT}" \
    -- grep -Eq "^[[:space:]]*-[[:space:]]+${plugin}[[:space:]]*$" \
    /usr/local/apisix/conf/config.yaml

  echo "--> Plugin file and registration verified: ${plugin}"
done

echo "--> All custom plugin files and registration configurations verified."

# 12. Wait for APISIX Ingress Controller readiness
echo "==> Awaiting readiness of APISIX ingress controller..."

kubectl rollout status deployment/apisix-ingress-controller \
  --namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}" \
  --timeout=180s

# 13. Display installation summary
echo ""
echo "==> Apache APISIX and Ingress Controller successfully installed and ready!"
echo "--> Helm chart version: ${CHART_VERSION}"
echo "--> Kubernetes context: ${EXPECTED_CONTEXT}"
echo "--> Namespace: ${NAMESPACE}"
echo "--> Custom plugins (${#CUSTOM_PLUGINS[@]}):"

for plugin in "${CUSTOM_PLUGINS[@]}"; do
  echo "    - Plugin: ${plugin}"
  echo "      ConfigMap: ${PLUGIN_CONFIGMAP_PREFIX}-${plugin}"
done

echo ""

kubectl get pods,svc \
  --namespace "${NAMESPACE}" \
  --context "${EXPECTED_CONTEXT}"