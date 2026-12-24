# Human and service identity

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

Use three distinct credential profiles. A human-initiated internal request
requires both delegated user authority and an authenticated immediate workload.

## EXTERNAL_USER — Keycloak lightweight JWT

| Realm | Approved frontend clients |
|---|---|
| `carzoneauto-external` | `customer-web`, `customer-mobile` |
| `carzoneauto-internal` | `employee-web`, `employee-mobile` |

Both customer and employee logins are external to the gateway. An employee
realm token is not automatically an internal service credential.

For login and refresh, APISIX enforces the [edge plugin contract](../../../../infra/apisix/plugins/edge-authentication.lua):

- Select an exact trusted issuer and its configured JWKS endpoint. Verify RS256
  signatures with trusted keys. Never build a retrieval URL from token claims.
- Require the sole audience `carzoneauto-api`, payload `typ=Bearer`,
  `credential_type=EXTERNAL_USER` and an approved realm-specific `azp`.
- Require nonblank `sub`, `sid` and `jti`. Identify the human by the pair
  `(iss, sub)`. A session ID or token ID alone does not identify a person.
- Check integer issue and expiry times, positive lifetime up to 300 seconds,
  issue time no more than 30 seconds ahead and `nbf` when present.
  Reject expired tokens. Keep test clients confined to local configuration.

Keep the human marker off ID tokens and service credentials. Do not enable
service accounts on frontend clients. Confirm real login and refresh outputs
include the required subject before rollout. Keep dynamic business permissions
and store membership out of the lightweight profile.

## INTERNAL_USER — Biscuit

The issuer signs the authority block. Define one versioned vocabulary for
trusted human identity, source session, grant identifier, permitted purpose,
recipient set, operations, resources and expiry. These are proposed semantics,
not a finalized wire schema. Bind authority facts to the trusted issuer and
derive request facts from the receiving service's own context.

Each child retains all inherited checks. A recipient validates the whole
credential, its own eligibility and the actual action. A user identity alone
does not authorize the action. See [delegation rules](07-biscuit-delegation.md).

## INTERNAL_SERVICE — Linkerd workload identity

The Linkerd proxy presents a workload certificate associated with its
Kubernetes namespace and ServiceAccount. This identifies the immediate peer.
Replicas sharing that account share the identity. It does not attest the
application binary or establish the original human or earlier call chain.
Apply [mesh policies](05-mtls-and-service-communication.md) independently
of any human credential.
