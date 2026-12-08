# Trust Model and Security Principles

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.2.0 |
| Jira Reference | TIRE-420 |

## 1. Purpose

This document establishes the trust model and security
principles of the CarZoneAuto authentication architecture.

These principles define the constraints that subsequent
security implementations must satisfy.

## 2. Trust Model

No component receives implicit trust solely because it
operates within the internal network.

Trust must be explicitly established, independently
verifiable, restricted to an intended purpose, and
limited to an appropriate duration.

Zero trust does not imply the absence of trusted
authorities.

Instead, it requires explicitly defined trust relationships
and independently enforced security requirements.

## 3. Trusted Authorities

| Component | Trusted Responsibility |
|---|---|
| Keycloak | Human authentication, exchange-client authentication, and human OAuth credential issuance |
| SPIRE | Node/workload attestation, SPIFFE identity issuance, rotation, and trust bundles |
| APISIX | External credential validation, approved token exchange, and routing |
| Shared Security Framework | Internal credential validation and security enforcement |
| Identity & Access | Authoritative system-level authorization |
| Domain Microservices | Resource state and resource-specific policies |

Each component is trusted only within its assigned
responsibility.

APISIX must not independently create trusted human
identities.

Microservices must not independently issue credentials
that other services automatically trust.

Keycloak authentication must not automatically grant
business permissions.

## 4. Trust Boundaries

```mermaid
flowchart TB
    subgraph EXTERNAL["External Environment"]
        FE["Frontend"]
    end

    subgraph EDGE["External Authentication Boundary"]
        GW["APISIX"]
    end

    subgraph IDENTITY["Credential Authority"]
        KC["Keycloak"]
    end

    subgraph INTERNAL["Independent Microservice Boundaries"]
        A["Automotive Operations"]
        B["Automotive Product"]
        C["Identity & Access"]
        D["Store Management"]
        E["Notification"]
    end

    FE <-->|"OpenID Connect"| KC
    FE -->|"Lightweight JWT"| GW
    GW <-->|"OAuth Token Exchange"| KC

    GW -->|"Internal JWT"| A
    GW -->|"Internal JWT"| B
    GW -->|"Internal JWT"| C
    GW -->|"Internal JWT"| D
    GW -->|"Internal JWT"| E

    A <-->|"Authenticated Internal Communication"| B
    A <-->|"Authenticated Internal Communication"| C
```

Each protected microservice constitutes an independent
security enforcement boundary.

The illustrated communication paths represent logical
relationships rather than unrestricted routing permissions.

Network isolation provides defense in depth but does
not replace application-level authentication.

## 5. Security Principles

### ZTA-AUTH-SP-001: No Implicit Network Trust

Internal network membership must not automatically
grant access to protected resources.

IP addresses, DNS names, container names, and network
locations must not independently establish authenticated
identity.

### ZTA-AUTH-SP-002: Explicit Credential Authorities

Keycloak is trusted for external and internal human OAuth credentials.
SPIRE is trusted for workload attestation and SPIFFE service credentials.
Their identities and validation profiles must not be conflated. Introducing
another authority requires an explicit architectural decision.

### ZTA-AUTH-SP-003: External Data Minimization

External access credentials must contain only the
information required for external authentication
and approved token exchange.

Keycloak Lightweight Access Tokens should be used
to minimize unnecessary claim exposure.

Lightweight tokens must not be treated as encrypted
or opaque credentials.

### ZTA-AUTH-SP-004: Credential Boundary Isolation

External and internal access credentials must follow
distinct validation profiles.

Internal endpoints must not accept external credentials.

External API endpoints must not accept internal credentials
as substitutes for approved external credentials.

Credential isolation must be enforced through trusted
issuer, audience, and credential profile validation.

### ZTA-AUTH-SP-005: Independent Credential Verification

Every protected microservice must independently verify
the credentials presented to it.

Successful authentication at the API Gateway does not
eliminate downstream authentication requirements.

### ZTA-AUTH-SP-006: Strict Audience Enforcement

Every internal JWT access credential must identify its intended recipient.

A receiving microservice must reject credentials that
do not satisfy its exact audience contract.

The INTERNAL_USER JWT profile requires a single intended microservice
audience. X.509-SVID service credentials have no audience claim; mTLS must
verify the expected server SPIFFE ID and receiver-side caller restrictions.

A valid signature or recognized OAuth client must not
override an audience mismatch.

### ZTA-AUTH-SP-007: Restricted Token Exchange

Token exchange must be restricted according to:

- Authenticated requesting OAuth client.
- Valid subject token.
- Approved target audience.
- Applicable scope restrictions.
- Applicable delegation restrictions.

External clients must not directly determine internal
credential audiences.

Token exchange must not introduce unauthorized
privilege escalation.

### ZTA-AUTH-SP-008: Short-Lived Internal Credentials

Internal credentials must have bounded lifetimes.

Credential lifetimes should minimize exposure following
credential theft or compromise.

Exchanged credentials must not extend the underlying
human authentication authority beyond approved limits.

Short-lived credentials do not replace permission
revocation mechanisms.

### ZTA-AUTH-SP-009: Human and Service Identity Separation

Human credentials and service credentials must remain
independently distinguishable.

A service credential must not automatically establish
human identity.

A human credential must not automatically establish
the identity of the presenting workload.

Protected endpoints must define their accepted
credential categories.

### ZTA-AUTH-SP-010: Human Identity Preservation

User-initiated operations requiring human authorization
must preserve the authenticated human identity.

Human identity must be resolved using verified issuer
and subject information.

Unverified identity headers must not establish
authenticated identity.

### ZTA-AUTH-SP-011: Authentication and Authorization Separation

Dynamic business roles and permissions must remain
outside external and internal authentication credentials.

Keycloak must not become the authoritative source of
CarZoneAuto business authorization data.

Authentication establishes identity.

Authorization determines whether an authenticated
principal may perform a requested operation.

### ZTA-AUTH-SP-012: Transport Security

Protected production communication must use TLS.

TLS must establish server authentication and transport
confidentiality.

Disabling mutual TLS must not implicitly disable
server-side TLS.

### ZTA-AUTH-SP-013: Configurable Mutual TLS

Microservices should support configurable mutual TLS
requirements.

Individual protected endpoints may impose additional
authenticated-peer requirements.

Endpoint-level requirements must be compatible with
the underlying TLS listener configuration.

### ZTA-AUTH-SP-014: Least Privilege

OAuth clients, credentials, and internal components
must receive only the authority required for their
intended responsibilities.

Least privilege applies to:

- OAuth client registrations.
- Token exchange authority.
- Credential audiences.
- Credential scopes.
- Service communication.
- Administrative access.

### ZTA-AUTH-SP-015: Default Deny

Protected operations must be denied unless all
applicable security requirements are satisfied.

Infrastructure failures must not silently bypass
authentication or authorization controls.

Public endpoints must be explicitly configured.

### ZTA-AUTH-SP-016: Credential Confidentiality

Access tokens, refresh tokens, client secrets, private
keys, and other sensitive authentication material
must be protected against unauthorized disclosure.

Raw credentials must not appear in:

- Application logs.
- Error responses.
- Distributed tracing attributes.
- Monitoring events.
- Unnecessary persistence.

### ZTA-AUTH-SP-017: Explicit Caller Authentication Guarantees

OAuth client authentication at the token endpoint
establishes the identity of the credential requester.

It does not independently establish the identity of
the workload presenting a bearer token.

Claims such as azp must not be treated as cryptographic
proof of the current request sender.

Operations requiring stronger caller authentication
must enforce an appropriate peer authentication or
sender-constrained credential mechanism.

For the SPIRE internal-service profile, mTLS is required. DISABLED or OPTIONAL
listener settings cannot authorize service-only calls without an authenticated
peer. SPIRE outages must not trigger fallback to unauthenticated traffic or
unapproved Keycloak service tokens. Existing unexpired SVIDs may be used only
while trust validation and all applicable policies continue to hold.

## 6. Security Invariants

| ID | Invariant |
|---|---|
| AUTH-INV-001 | Invalid signatures must be rejected |
| AUTH-INV-002 | Untrusted issuers must be rejected |
| AUTH-INV-003 | Expired credentials must be rejected |
| AUTH-INV-004 | Incorrect audiences must be rejected |
| AUTH-INV-005 | External tokens must not access internal endpoints |
| AUTH-INV-006 | Internal tokens must not bypass external credential requirements |
| AUTH-INV-007 | Unauthorized token exchange must be rejected |
| AUTH-INV-008 | Service credentials must not impersonate human identities |
| AUTH-INV-009 | Unverified identity headers must not establish authentication |
| AUTH-INV-010 | Required peer authentication must not be bypassed |
| AUTH-INV-011 | Missing security requirements must result in default denial |
| AUTH-INV-012 | Business authorization must not rely on JWT role claims |

## 7. Failure Handling

| Failure | Expected Behavior |
|---|---|
| Invalid external token | Reject at API Gateway |
| Unauthorized token exchange | Reject exchange |
| Keycloak unavailable | Fail closed when issuance is required |
| Invalid internal token | Reject at receiving microservice |
| Incorrect audience | Reject credential |
| Missing required claims | Reject credential |
| Unknown signing key | Reject unless resolved through trusted key retrieval |
| Required peer authentication fails | Reject connection or request |
| Authorization denied | Reject protected operation |

Previously issued credentials may continue to be accepted
during credential authority outages only when all applicable
validation and authorization requirements remain satisfied.

Infrastructure outages must not trigger insecure credential
fallback mechanisms.

## 8. HTTP Error Semantics

| HTTP Status | Meaning |
|---|---|
| 401 Unauthorized | Valid authentication cannot be established |
| 403 Forbidden | Authenticated principal lacks required authority |
| 503 Service Unavailable | Required security infrastructure is unavailable |

Transport-level authentication failures may terminate
connections before an HTTP response is possible.

## 9. Current Limitations

The initial OAuth-based architecture does not inherently
provide:

- Immediate termination of existing connections after workload registration changes.
- Application authorization merely from a valid SPIFFE identity.
- Cryptographic binding of every bearer token to its sender.
- Complete protection against stolen bearer token replay.
- Immediate revocation of every locally validated JWT.

These limitations must be considered when defining
security requirements for protected operations.