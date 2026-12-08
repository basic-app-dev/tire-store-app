# mTLS and Service Communication

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.2.0 |
| Jira Reference | TIRE-420 |

## 1. Purpose

This document defines the authentication and transport
security requirements for internal service communication.

Internal communication uses SPIRE-issued X.509-SVIDs for workload
authentication over mTLS. Calls requiring human authority additionally
carry recipient-specific Keycloak user JWTs. SPIRE is included in this
design; deployment and integration remain to be validated.

## 2. Communication Categories

| Communication | Credential Mechanism |
|---|---|
| Frontend to API Gateway | Lightweight Access Token |
| API Gateway to Microservice | Keycloak exchanged user JWT + SPIRE mTLS |
| User-authorized Service to Service | Keycloak exchanged user JWT + SPIRE mTLS |
| Autonomous Service to Service | SPIRE X.509-SVID mTLS + service authorization |
| Scheduled Background Processing | SPIRE X.509-SVID mTLS for downstream calls |

Every protected internal communication path must use
an approved credential mechanism.

## 3. User-Authorized Communication

A microservice may perform an operation that requires
the authority of an authenticated human user.

The receiving microservice must establish the original
human identity from a valid internal user credential.

The credential must identify the receiving microservice
as its intended audience.

The receiving microservice independently evaluates
the applicable authorization requirements.

The exact multi-hop token exchange mechanism is
defined in the OAuth Token Exchange proposal.

## 4. Autonomous Service Communication

A service executes approved operations under its own authority, such as
notification delivery, scheduled maintenance, or inventory reconciliation.
SPIRE assigns its workload identity based on node/workload attestation and
registration policies. The Workload API supplies an X.509-SVID, its private key,
and trust bundles; these must be refreshed as updates arrive.

```mermaid
sequenceDiagram
    participant A as Calling Service
    participant SA as SPIRE Agent / Server
    participant B as Receiving Service
    A->>SA: Workload API identity request
    SA->>SA: Attest workload and match registration
    SA-->>A: X.509-SVID, key, trust bundles
    Note over B: B obtains its own SVID and bundles
    A->>B: Establish mutual TLS
    A->>A: Verify expected server SPIFFE ID
    B->>B: Verify caller SPIFFE ID and trust
    A->>B: Service-authorized request
    B->>B: Enforce endpoint service authorization
    B-->>A: Response
```

SPIRE is not called remotely for every business request. Peers validate
credentials using their trusted bundles. A valid certificate alone does not
permit every operation. The receiving service applies explicit caller policies.
X.509-SVIDs have no OAuth audience; verify destination identity on the caller
and permitted caller identity on the receiver. Keycloak service JWTs are not
required for this baseline and must not become an automatic fallback.

## 5. Human and Service Authority

A user-triggered operation does not necessarily require
human authority at every downstream service.

An approved business workflow may execute certain
operations under service authority.

For example, an authorized work order operation may
trigger notification delivery under the authority of
the Automotive Operations Service.

However, service authority must not be used to bypass
operations that explicitly require human authorization.

Each internal endpoint must define its accepted
credential categories and authority requirements.

## 6. Transport Security

Protected production communication must use TLS.

TLS provides:

- Transport confidentiality.
- Transport integrity.
- Server authentication.

Mutual TLS additionally establishes cryptographic
authentication of the client peer.

Human-authorized calls still require independent user JWT verification.
Service-only calls authenticate through validated SPIFFE mTLS peer identity
and do not require a second Keycloak JWT under this profile.

## 7. Mutual TLS Configuration

Listeners may support the following transport modes. Internal SPIRE-authenticated
paths require a validated client SVID: use REQUIRED, or OPTIONAL only when the
endpoint framework rejects every request without an authenticated SPIFFE peer.
DISABLED cannot serve the INTERNAL_SERVICE profile.

| Mode | Behavior |
|---|---|
| DISABLED | Server-side TLS without client certificate authentication |
| OPTIONAL | Request and validate client certificates when presented |
| REQUIRED | Require a valid client certificate during TLS negotiation |

Disabling mutual TLS does not disable server-side TLS.

When a client certificate is presented, invalid or
untrusted certificates must not be silently accepted.

## 8. Endpoint-Level Peer Requirements

Individual endpoints may require authenticated peers
even when the service listener uses OPTIONAL mutual TLS.

Illustrative configuration:

```yaml
security:
  transport:
    mtls:
      mode: OPTIONAL

  endpoints:
    - path: /internal/**
      require-mtls: true
```

This configuration represents a proposed shared
framework contract.

TLS negotiation occurs before HTTP endpoint resolution.

Therefore, endpoint-level requirements cannot dynamically
change the TLS handshake of an existing connection.

Instead, the security framework must verify whether
an authenticated client certificate was established
for the current connection.

A configuration requiring mutual TLS at an endpoint
must be rejected if the listener cannot authenticate
client certificates.

## 9. Peer Identity Verification

A valid client certificate alone does not automatically
authorize communication.

Where mutual TLS is required, the receiving service
must verify:

- Certificate trust chain.
- Certificate validity.
- Approved certificate identity.
- Applicable peer identity mapping.
- Endpoint-specific caller restrictions.

The certificate identity must be derived from a
trusted certificate attribute rather than an unverified
request header.

If TLS terminates at a trusted proxy, the architecture
must explicitly establish how authenticated peer
information reaches the application securely.

## 10. OAuth Credentials and Peer Authentication

OAuth access tokens and mutual TLS provide different
security properties.

| Mechanism | Security Property |
|---|---|
| Signed JWT | Credential integrity and authenticated claims |
| Audience validation | Intended recipient restriction |
| OAuth client authentication | Authentication of credential requester |
| TLS | Server authentication and encrypted transport |
| mTLS | Cryptographic authentication of the connection peer |
| Sender-constrained token | Binding of credential use to an approved key |

An OAuth authorized party claim does not independently
prove that the current request originated from that client.

Mutual TLS alone does not automatically bind an
access token to the authenticated peer.

Where credential binding is required, an explicit
binding mechanism must be implemented and verified.

## 11. SPIRE Infrastructure and Lifecycle

Deploy SPIRE Server and node Agents with appropriate node/workload attestors.
Registration policies must bind service identities to controlled workload
selectors; access to Agent sockets and registration administration must be restricted.
Choose the trust domain and expected peer SPIFFE IDs explicitly.

Consume SVID and trust-bundle updates through a supported Workload API integration
or an explicitly trusted proxy/SDS integration. Protect private keys, renew
credentials before expiry, support overlapping bundle/key rotation, and define
maximum connection lifetimes and revalidation behavior. Certificate expiry or
registration removal does not automatically terminate an established TLS connection.

If TLS terminates at a proxy, prevent direct application bypass and authenticate
peer-context propagation. Never trust client-supplied identity headers.
Server availability, persistence, recovery, attestor configuration, registration
ownership, and integration with Spring Boot/APISIX remain implementation decisions.

## 12. Internal Communication Restrictions

Internal communication should follow explicit
service-to-service access policies.

A service must not receive unrestricted access to
all internal endpoints solely because it possesses
a valid OAuth credential.

The receiving service must enforce:

- Expected destination SPIFFE identity and approved caller identity.
- Expected audience when a user JWT is required.
- Accepted credential category.
- Applicable caller restrictions.
- Required peer authentication.
- Applicable authorization requirements.

## 13. Failure Handling

| Failure | Expected Behavior |
|---|---|
| Invalid service credential | Reject request |
| Incorrect human JWT audience | Reject request |
| Unexpected peer SPIFFE ID or trust domain | Reject connection or request |
| Expired credential | Reject request |
| Missing required client certificate | Reject connection or request |
| Invalid client certificate | Reject connection |
| Unauthorized peer identity | Reject request |
| SPIRE unavailable and no valid workload credentials available | Fail closed; no transport downgrade |
| Keycloak unavailable | Fail closed when human credential issuance is required |

Required mutual TLS must not be silently downgraded
to unauthenticated client communication.

## 14. Verification Requirements

- Unauthorized workloads cannot obtain another service's identity.
- Both peers reject unknown trust domains, invalid/expired certificates, and
  unexpected SPIFFE identities, even when the certificate chain is otherwise valid.
- Service-only calls succeed without a Keycloak JWT only on approved endpoints.
- User-authorized endpoints reject missing/invalid user JWTs despite valid mTLS.
- Valid identity does not bypass endpoint or business authorization.
- SVID renewal and trust-bundle rollover work without insecure fallback.
- SPIRE/Agent outages, expired credentials, and existing connection lifecycle
  satisfy an explicit fail-closed and bounded-lifetime policy.
- Proxy-terminated paths reject spoofed identity headers and direct bypass.
- External APISIX endpoints never accept SVIDs as external-human credentials.

JWT-SVIDs and cross-domain federation require separate design and tests if adopted.

## 15. Open Decisions

- SPIRE deployment topology, availability, recovery, and version pins.
- SPIFFE trust domain and per-service identity naming.
- Node/workload attestors, selectors, and registration administration.
- Direct application versus trusted proxy integration for Spring Boot and APISIX.
- SVID lifetime, rotation, bundle rollover, and connection lifetime policies.
- Endpoint-specific caller authorization and user-plus-workload identity checks.
- Migration and rollback without accepting weaker authentication as fallback.
