# Zero Trust Architecture — authentication and delegation

**Version 0.3 · Provisionally approved for evaluation · TIRE-420**

This is a design proposal for CarZoneAuto. It does not describe a verified deployment.
Keycloak authenticates customers and employees. Biscuit carries delegated human
authority inside the cluster. Linkerd authenticates the immediate workload at each hop.

## Architecture guide

1. [Architecture overview](01-architecture-overview.md)
2. [Trust model and security principles](02-trust-model-and-security-principles.md)
3. [Human and service identity](03-human-and-service-identity.md)
4. [Biscuit issuance and gateway integration](04-biscuit-issuance-and-gateway-integration.md)
5. [Linkerd mTLS and service communication](05-mtls-and-service-communication.md)
6. [Shared Spring Boot security framework](06-shared-security-framework.md)
7. [Biscuit cache and delegation contract](07-biscuit-delegation.md)

## Credentials and components

| Credential | Issuer | What a recipient verifies |
|---|---|---|
| EXTERNAL_USER | Keycloak | APISIX verifies a lightweight JWT from an approved customer or employee realm. |
| INTERNAL_USER | Dedicated Biscuit issuer | Each backend verifies the signed user identity and every restriction against the actual request. |
| INTERNAL_SERVICE | Linkerd identity controller | The receiving proxy authenticates the immediate caller's Kubernetes ServiceAccount using mTLS. |

| Component | Responsibility |
|---|---|
| Keycloak | Authenticate users, issue and refresh external tokens, publish verification keys. |
| APISIX | Sanitize client headers, block internal routes, enforce the public allowlist, validate external JWTs and route requests. |
| Biscuit sidecar | One per gateway Pod. Cache parents in memory, derive a restricted child per request and return only the child to APISIX. |
| Biscuit issuer | Separate internal Deployment and Service. Authenticate gateway workloads, verify the source credential, determine allowed authority and sign parents. Only the issuer controls the root signing key. |
| Linkerd | Proxy traffic between meshed Pods, rotate workload certificates and enforce caller and route policies. |
| Spring Boot services | Use a shared verification library, enforce business rules and restrict credentials before delegation. No backend Biscuit sidecar is required. |

## Protected request

```mermaid
sequenceDiagram
    participant F as Frontend
    participant K as Keycloak
    participant G as APISIX
    participant S as Local Biscuit sidecar
    participant I as Biscuit issuer
    participant A as Service A
    participant B as Service B
    F->>K: Login or refresh
    K-->>F: Lightweight access JWT
    F->>G: Request with external JWT
    G->>G: Validate JWT and sanitize request
    G->>S: Local call with credential and canonical request context
    S->>S: Look up valid parent
    opt Missing, expired or invalidated parent
        S->>I: Request parent over mTLS with source credential
        I->>I: Verify identity and authorize grant
        I-->>S: Signed parent Biscuit
        S->>S: Verify and cache parent
    end
    S->>G: Child restricted to this request
    G->>A: Child over mTLS
    A->>A: Verify and authorize
    A->>B: Same or narrower Biscuit over mTLS
    B->>B: Independently verify and authorize
```

1. APISIX verifies the signature with trusted issuer-specific keys, algorithm, issuer,
   nonblank `sub`, `sid` and `jti`, exact gateway audience `carzoneauto-api`, time bounds, approved client and
   `credential_type=EXTERNAL_USER`. Preserve the existing session and token profile checks.
   Reject ID tokens and internal credentials at the edge, including on cache hits.
2. The local sidecar derives restrictions from an approved route mapping and validated
   request context. The issuer independently limits the parent grant. A requested
   appointment ID alone never proves ownership.
3. APISIX replaces the external credential with the child for the business backend.
   Strip client-supplied identity and internal credential headers. Never forward the
   parent or expose it to the frontend. Fail closed on protected routes if issuance,
   attenuation or verification fails.
4. Every recipient checks its own authorization requirements. See the
   [delegation and cache contract](07-biscuit-delegation.md) for multi-hop examples.

## Other request paths

- **Public reads.** Explicitly allowlisted catalog and public availability reads can
  use workload mTLS alone. Expose only public data and preserve edge header sanitization.
- **Service-initiated work.** A scheduled task can use workload identity alone only
  when the endpoint explicitly authorizes that operation for the workload. A missing
  or expired user credential never converts a protected request into a service-only call.

## Deployment and trust boundaries

Use Helm for platform components and Kustomize for workload manifests and policies.
Start with one APISIX replica for development. Each additional replica gets its own
Biscuit sidecar, local cache and Linkerd proxy. No shared Redis cache is assumed.
The issuer scales independently. Evaluate APISIX `forward-auth` for the local call.
Validate plugin ordering, route context, credential replacement, timeouts and rejection
behavior before selecting the integration.

Use a dedicated Kubernetes ServiceAccount per workload. Require authenticated mTLS
and default-deny policies for cross-Pod calls, including gateway-to-backend and
sidecar-to-issuer traffic. Explicitly allow only intended callers and routes.
APISIX and its sidecar share a Pod identity. The issuer cannot distinguish them
by mesh identity alone. Bind the local interface to loopback or a protected Unix socket.
Keep issuer signing keys out of gateway Pods.

The mesh authenticates the immediate peer, not the full call history. Enforce peer
restrictions at the receiving proxy. If application policies need that identity,
establish a trusted proxy-to-application handoff before relying on it.

## References

- [Biscuit specification](https://doc.biscuitsec.org/reference/specifications)
- [Linkerd automatic mTLS](https://linkerd.io/docs/features/automatic-mtls/) and [authorization policies](https://linkerd.io/docs/features/server-policy/)
- [APISIX forward-auth](https://apisix.apache.org/docs/apisix/plugins/forward-auth/)