# OAuth Token Exchange

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.2.0 |
| Jira Reference | TIRE-420 |

## 1. Purpose

This document defines the mechanism through which
external access credentials are exchanged for restricted
internal access credentials.

The proposed implementation leverages Keycloak Standard
Token Exchange V2, based on OAuth 2.0 Token Exchange
(RFC 8693).

No custom Internal Credential Issuer is required.

This mechanism covers human-authorized calls. SPIRE provides workload identity
and mTLS for internal transport; service-only calls use the INTERNAL_SERVICE
X.509-SVID profile instead of OAuth Client Credentials. Components requesting
user-token exchange still need approved Keycloak OAuth client authentication.
SPIRE mTLS alone does not satisfy that token-endpoint authentication contract.

## 2. Objectives

- Separate external and internal credentials.
- Preserve authenticated human identity.
- Restrict internal credentials to intended recipients.
- Minimize internal credential lifetimes.
- Prevent unauthorized token exchange.
- Prevent privilege escalation through token exchange.
- Minimize custom credential issuance infrastructure.

## 3. Exchange Participants

| Participant | Responsibility |
|---|---|
| Subject | Authenticated human user |
| Requesting Client | OAuth client requesting token exchange |
| Authorization Server | Keycloak |
| Target Audience | Intended receiving microservice |
| Resource Server | Microservice consuming the exchanged token |

The API Gateway acts as the initial requesting client.

Internal microservices may also act as requesting
clients when approved multi-hop communication is required.

## 4. Gateway Token Exchange Flow

```mermaid
sequenceDiagram
    participant G as APISIX
    participant K as Keycloak
    participant S as Microservice

    G->>G: Validate lightweight external token
    G->>G: Resolve target audience

    G->>K: Authenticate OAuth client
    G->>K: Submit token exchange request

    K->>K: Validate subject token
    K->>K: Validate requesting client
    K->>K: Enforce exchange restrictions

    K-->>G: Restricted internal JWT

    G->>S: Forward request with internal JWT

    S->>S: Independently validate credential
```

## 5. Token Exchange Request

The gateway invokes the token endpoint belonging to
the realm that issued the original human credential.

Illustrative employee realm endpoint:

```http
POST /realms/carzoneauto-internal/protocol/openid-connect/token
Content-Type: application/x-www-form-urlencoded
```

Illustrative request parameters:

```text
grant_type=urn:ietf:params:oauth:grant-type:token-exchange

subject_token=<external-lightweight-token>

subject_token_type=urn:ietf:params:oauth:token-type:access_token

requested_token_type=urn:ietf:params:oauth:token-type:access_token

audience=automotive-operations-internal
```

The gateway must authenticate itself using its approved
confidential OAuth client authentication mechanism.

Client secrets, private-key JWT authentication, and
mutual TLS client authentication are potential mechanisms
subject to configuration and architectural review.

## 6. Token Exchange Response

An illustrative successful response is:

```json
{
  "access_token": "<signed-internal-jwt>",
  "issued_token_type": "urn:ietf:params:oauth:token-type:access_token",
  "token_type": "Bearer",
  "expires_in": 30
}
```

The response represents the intended exchange contract.

Exact response fields and token lifetime behavior
must be validated against Keycloak.

Refresh tokens should not be issued or used for
short-lived internal access credentials.

## 7. Dual-Realm Exchange

The platform maintains separate customer and employee
identity realms.

Standard Token Exchange operates within the same
Keycloak realm.

Therefore, the gateway must resolve the appropriate
realm using the verified issuer of the original token.

```mermaid
flowchart TD
    GW["APISIX API Gateway"]
    ISS["Verified External Token Issuer"]

    CR["Customer Realm"]
    ER["Employee Realm"]

    CT["Internal Customer JWT"]
    ET["Internal Employee JWT"]

    GW --> ISS

    ISS -->|"Customer issuer"| CR
    ISS -->|"Employee issuer"| ER

    CR --> CT
    ER --> ET
```

The gateway must use a fixed allowlist of trusted
issuers and corresponding token endpoints.

Untrusted issuer values must not determine arbitrary
token endpoint URLs.

Each realm must contain the OAuth client registrations
required for its approved exchange operations.

Cross-realm token exchange is outside the initial
architecture.

## 8. Audience Resolution

The requested internal audience must be derived from
trusted gateway routing configuration.

Illustrative route mappings:

| Route | Internal Audience |
|---|---|
| /api/v1/identity/** | identity-access-internal |
| /api/v1/automotive-operations/** | automotive-operations-internal |
| /api/v1/automotive-product/** | automotive-product-internal |
| /api/v1/stores/** | store-management-internal |

These mappings are illustrative and must be reconciled
with the approved API contracts.

Internal-only routes must not become externally accessible
through generic gateway route mappings.

External clients must not directly control the audience
requested during token exchange.

The gateway must verify that the returned credential
satisfies the expected internal credential profile.

## 9. Exchange Restrictions

Keycloak configuration must ensure that:

- Only approved confidential clients may exchange tokens.
- The original subject token is valid.
- The requesting client is an authorized recipient
  of the subject token.
- The requested target audience is permitted.
- The resulting credential preserves the intended
  human identity.
- The resulting credential does not introduce unauthorized
  scope expansion.
- The resulting credential satisfies the intended
  lifetime restrictions.

The exact enforcement capabilities of Standard Token
Exchange must be validated before implementation.

If a required restriction cannot be enforced through
native configuration, an alternative mechanism must
be reviewed before implementation proceeds.

## 10. Lightweight Token Configuration

External access tokens must be configured as
Keycloak Lightweight Access Tokens.

The lightweight token must retain the claims required
for gateway validation and token exchange.

In particular, the intended gateway audience must
remain available in the lightweight credential.

The exchanged internal token should include the human
identity claims required by the receiving microservice.

Dynamic business roles and permissions must remain
excluded from both credential profiles.

## 11. Multi-Hop Token Exchange

A microservice may need to invoke another microservice
on behalf of an authenticated human user.

The original internal token must not be forwarded as
an access credential to an unintended recipient.

Instead, the calling microservice should obtain a new
recipient-specific credential through an approved
exchange operation.

```mermaid
sequenceDiagram
    participant A as Microservice A
    participant K as Keycloak
    participant B as Microservice B

    A->>A: Validate incoming user credential

    A->>K: Request exchanged credential for B

    K->>K: Authenticate client A
    K->>K: Validate subject token
    K->>K: Enforce exchange restrictions

    K-->>A: Internal user JWT for B

    A->>B: Request with recipient-specific JWT

    B->>B: Independently validate credential
    B->>B: Evaluate authorization

    B-->>A: Response
```

The following properties must be validated:

- Microservice A is an authorized recipient of its
  incoming credential.
- Microservice A may exchange the credential for B.
- The original human identity remains preserved.
- The exchange does not expand authority beyond
  approved restrictions.
- The new credential remains within applicable
  authentication validity limits.

Multi-hop token exchange is a proposed mechanism,
not a confirmed implementation capability.

## 12. Credential Caching

Requesting a new internal credential for every API
request may introduce additional latency and load
on Keycloak.

Controlled credential caching may be evaluated.

A cache entry must be isolated according to:

- Trusted issuer.
- Original subject token identity or fingerprint.
- Requesting OAuth client.
- Target audience.
- Requested scope.
- Applicable credential profile.

Credentials must not be shared between unrelated
users, sessions, clients, or target audiences.

Cached credentials must not be reused beyond their
expiration or applicable subject credential validity.

Caching must not silently weaken required session
revocation or authentication freshness guarantees.

Concurrent equivalent exchange requests may be
coalesced to reduce unnecessary token issuance.

The cache implementation and freshness policy remain
open architectural decisions.

## 13. Failure Handling

| Failure | Expected Behavior |
|---|---|
| Invalid subject token | Reject exchange |
| Invalid OAuth client authentication | Reject exchange |
| Unauthorized target audience | Reject exchange |
| Invalid returned credential | Do not forward request |
| Keycloak unavailable | Fail closed when exchange is required |
| Expired cached credential | Obtain new credential or reject |
| Token exchange timeout | Return appropriate infrastructure failure |

The gateway must not forward the original external
token when token exchange fails.

Retries must be bounded to avoid amplifying credential
authority outages.

## 14. Performance Evaluation

The implementation should measure:

- Token exchange latency.
- End-to-end authenticated request latency.
- Token issuance throughput.
- Keycloak CPU and memory utilization.
- Credential cache hit ratio.
- Exchange failure rate.
- Behavior during Keycloak outages.

Measurements should include median, p95, and p99
request latency.

Credential lifetime and caching decisions should be
based on measured performance and security requirements.

## 15. Validation Requirements

The pinned Keycloak version must be tested for:

- Lightweight Access Token issuance.
- Local lightweight token validation.
- Lightweight-to-regular token exchange.
- Exact target audience enforcement.
- Internal token lifetime configuration.
- Business role claim exclusion.
- Business permission claim exclusion.
- Dual-realm exchange configuration.
- Multi-hop token exchange.
- Unauthorized exchange rejection.
- Subject credential expiration handling.
- Session revocation behavior.
- Signing-key rotation behavior.

APISIX integration must also be evaluated to determine
whether existing plugins are sufficient or a custom
integration is required.

## 16. References

- [Keycloak Token Exchange](https://www.keycloak.org/securing-apps/token-exchange)
- [Keycloak Server Administration Guide](https://www.keycloak.org/docs/latest/server_admin/)
- [RFC 8693 - OAuth Token Exchange](https://www.rfc-editor.org/rfc/rfc8693)
- [RFC 8725 - JWT Best Current Practices](https://www.rfc-editor.org/rfc/rfc8725)