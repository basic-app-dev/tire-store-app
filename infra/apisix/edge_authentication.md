# TIRE-245: Edge JWT verification

Protected backend HTTPRoute rules reference `tire-store-edge-jwt` (a native
APISIX PluginConfig). Its rewrite-phase `serverless-pre-function` uses the
APISIX-bundled `resty.openidc.jwt_verify` for RS256 signature verification and
JWKS retrieval. A small Lua adapter selects one of the two fixed realm/JWKS
pairs and requires a verified issuer, `aud=carzoneauto-api`, numeric unexpired
`exp`, and valid `nbf` when supplied. Untrusted token values never construct
network endpoints. JWT verification caches are disabled; JWKS caching remains
bounded to 300 seconds. Failures return 401 without forwarding the request.
No client secret or token introspection is needed.

This adapter supports both customer and employee realms on the same routes.
Missing `sub` or `account_type` is allowed for external lightweight tokens.
It does not turn authentication into business authorization.

## Configuration

- `edge-jwt-policy.json`: trusted issuers, JWKS addresses, audience and public
  method/path allowlist.
- `edge-jwt.lua`: reviewed validation logic.
- `../../scripts/gateway/render-edge-jwt.py`: builds the checked-in PluginConfig
  at `../kubernetes/overlays/local/gateway/edge-jwt.yaml` (JSON is valid YAML).

After editing the policy or Lua, run from the repository root:

```sh
python3 scripts/gateway/render-edge-jwt.py
python3 scripts/gateway/render-edge-jwt.py --check
```

The local issuer remains `http://localhost:8083/realms/<realm>` because that is
what the current Keycloak signs. The gateway fetches keys from
`http://host.docker.internal:8083` to reach Docker Desktop's host-published
Keycloak port. Confirm this hostname/port is reachable from the kind cluster
before deploying. For Linux or another environment, explicitly configure the
reachable JWKS addresses and actual token issuers. Production must use trusted
HTTPS endpoints; TLS certificate verification is enabled.

## Public routes

The allowlist preserves GET catalog entries, GET nearby stores, GET store
profiles/hours/services/appointment availability, and POST batch prices.
Store IDs are UUID-shaped. All other matched backend paths require a bearer
token, including writes, employee bay schedules and customer onboarding.
This follows the activity contracts in automotive-product.md and
store-management.md. Do not exempt an entire stores or identity prefix.

Frontend routes are unchanged, so their login/callback routes stay reachable.
Keycloak authentication stays on its existing port. Kubernetes health probes
continue to call services directly; no new public Actuator route is introduced.

## Verification

```sh
# Dependency: Python cryptography; Docker must be running.
python3 scripts/gateway/test-edge-jwt.py
kubectl kustomize infra/kubernetes/overlays/local/gateway >/dev/null
```

The test starts an isolated APISIX 3.21.0 container and ephemeral JWKS server,
uses generated RSA keys, checks both realms, invalid signatures, issuer/key
confusion, audience/expiry enforcement, algorithm restrictions, missing and
malformed credentials, public exceptions, protected writes, and JWKS failure.
The temporary JWKS server binds to the host during the test so the container
can reach it; it serves only ephemeral public keys. No real user credentials
or changes to Keycloak/Kubernetes are involved. The test container is removed
on exit. A test-only access-phase response proves successful authentication;
it is not an application/backend integration test.

## Deployment and remaining work

`deploy-routes.sh` checks the generated manifest before applying it. APISIX's
`serverless-pre-function` must remain enabled (it is a default APISIX plugin).
The data-plane image is pinned to the tested version in `values-local.yaml`.
Use the existing install/deploy scripts after configuring a kind cluster.

TIRE-245 performs edge verification only. TIRE-246 owns trusted-header stripping
and internal-route protection; TIRE-399 owns token exchange/replacement.
Until those are complete, this is not the complete ZTA boundary and the external
Authorization header still reaches the backend. TIRE-247 owns the wider
end-to-end security suite. Existing backend validation must remain enabled.
