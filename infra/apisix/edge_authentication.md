# TIRE-245: Edge JWT verification

Protected backend HTTPRoute rules reference `tire-store-edge-jwt` (a native
APISIX PluginConfig). Its rewrite-phase `serverless-pre-function` uses the
APISIX-bundled `resty.openidc.jwt_verify` for RS256 signature verification and
JWKS retrieval. A small Lua adapter selects one of the two fixed realm/JWKS
pairs and requires a verified issuer, `aud=carzoneauto-api`, numeric unexpired
`exp`, and valid `nbf` when supplied. Version 2 additionally requires the
external-human profile described below. Untrusted token values never construct
network endpoints. JWT verification caches are disabled; JWKS caching remains
bounded to 300 seconds. Failures return 401 without forwarding the request.
No client secret or token introspection is needed.

This adapter supports both customer and employee realms on the same routes.
Missing `sub` or `account_type` is allowed for external lightweight tokens.
It does not turn authentication into business authorization.

## External-human contract (Version 2)

Protected edge routes accept only:

- RS256 access JWTs from the two configured issuers.
- Exact audience set `{carzoneauto-api}` (string or singleton array).
- `credential_type=EXTERNAL_USER` and payload `typ=Bearer`.
- A realm-specific approved frontend `azp`.
- Nonblank string `jti` and `sid`; integral `iat` and `exp`, `exp > iat`,
  maximum lifetime 300 seconds, and issuance no more than 30 seconds in the future.
- Unexpired `exp` with no expiry grace; valid `nbf` when supplied.

`sub` and `account_type` are not required at the public edge. This contract is
for session-backed human login/refresh. Sessionless flows are not implicitly accepted.
ID tokens, internal-user tokens, and service tokens are rejected even with a
trusted signature and matching gateway audience. A SPIRE certificate does not
substitute for the external bearer token.

Keycloak supplies the server-controlled marker through the end-user client scope,
with inclusion in access/lightweight tokens but not ID tokens. Assign that scope
only to approved human clients; disable service-account and token-exchange grants
on them. Never assign it to exchange/service clients. `azp` is an issuance/client
restriction, not proof of the current network sender. Scope administration remains
a trusted boundary: configuration drift must be audited, not treated as user input.

The local allowlist includes `test-customer-jwt` / `test-employee-jwt` in their
respective realms, plus the planned web/mobile client names. Test clients use
password grant only for local verification and must be removed from production
allowlists. Production frontend clients use authorization code flow, PKCE where
applicable, and no service-account, password, implicit, or token-exchange grants.

### Audience reconciliation

Keep `carzoneauto-api` as the gateway audience and the gateway's OAuth client ID
in each realm. A temporary client with that exact ID successfully exchanged a
real lightweight token in Keycloak 26.8.2 in both realms. This verifies compatibility
without renaming the existing audience to the earlier illustrative `apisix-gateway`.
The temporary clients were removed; persistent gateway exchange provisioning and
recipient-specific downstream tokens remain TIRE-399 work.

### Live realm update / audit

Startup import does not update existing realms. After authenticating kcadm in the
Keycloak container, use:

```sh
python3 scripts/keycloak/configure-external-profile.py
python3 scripts/keycloak/configure-external-profile.py --apply
```

The script preflights assignments in both realms, refuses unsafe clients, installs
or updates the marker, and sets current end-user client lifetimes to 300 seconds.
Future frontend clients must also be provisioned with the end-user default scope
and five-minute lifespan. Existing tokens lack the marker and will be rejected;
obtain a new login/refresh token. This does not revoke existing sessions.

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
profiles/hours/services/appointment availability, POST batch prices, fitment
lookup/validation, tire dimensions, and public inventory balances.
Store IDs are UUID-shaped. All other matched backend paths require a bearer
token, including writes, employee bay schedules and customer onboarding.
This follows ACT-PRD-001–006, 015–017, 023; ACT-STR-001–003/006; and
ACT-APT-001 in the automotive-product and store-management blueprints. Do not exempt an entire stores or identity prefix.

Frontend routes are unchanged, so their login/callback routes stay reachable.
Keycloak authentication stays on its existing port. Kubernetes health probes
continue to call services directly; no new public Actuator route is introduced.

## Verification

```sh
# Dependency: Python cryptography; Docker must be running.
python3 scripts/gateway/test-edge-jwt.py
# Real local Keycloak; temporary users/clients are created and removed:
python3 scripts/gateway/test-keycloak-edge-profile.py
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

### Verified coverage

The isolated suite checks wrong categories even when the other external claims
are valid, required claims, wrong-realm and service/exchange clients, exact audience,
time limits, public route methods, new-key discovery, old/new key overlap, and a
JWKS outage with an assertion that key retrieval was actually attempted.

The live suite tests both realms' real access, refreshed access, ID, exchanged
INTERNAL_USER, and service tokens. Internal/service fixtures deliberately use the
gateway audience to avoid proving rejection only by audience mismatch. It verifies
that the external marker is absent from ID tokens and that token exchange restores
the human subject. Service JWT fixtures exercise rejection only; they do not replace
the SPIRE design. The temporary `carzoneauto-api` client must not already exist;
once it does, run this validation in an isolated realm instead.

Neither suite tests browser authorization-code login or actual backend authorization.
Both use an isolated APISIX access-phase success handler. SPIRE deployment is not
part of these tests. Invalid or unverifiable credentials return 401 in this adapter;
more granular security-infrastructure error reporting is not implemented here.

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
