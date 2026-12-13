# mTLS and Service Communication

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.1.0 |
| Jira Reference | TIRE-396 |

## 1. Purpose

This document defines the authentication and transport
security requirements for internal service communication.

The initial architecture leverages OAuth credentials
and configurable TLS-based security.

SPIFFE/SPIRE is deferred to a future implementation phase.

## 2. Communication Categories

| Communication | Credential Mechanism |
|---|---|
| Frontend to API Gateway | Lightweight Access Token |
| API Gateway to Microservice | OAuth Token Exchange |
| User-authorized Service to Service | OAuth Token Exchange |
| Autonomous Service to Service | OAuth Client Credentials |
| Scheduled Background Processing | OAuth Client Credentials |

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

A microservice may perform an operation under its
own service authority.

Examples include:

- Notification delivery.
- Scheduled maintenance.
- Automated inventory reconciliation.
- Approved internal business workflows.

The calling service obtains a credential using OAuth
2.0 Client Credentials.

```mermaid
sequenceDiagram
    participant A as Calling Service
    participant K as Keycloak
    participant B as Receiving Service

    A->>K: Authenticate OAuth client
    A->>K: Client Credentials request

    K->>K: Validate client
    K->>K: Enforce credential issuance restrictions

    K-->>A: Recipient-specific service JWT

    A->>B: Authenticated internal request

    B->>B: Validate service credential
    B->>B: Verify intended audience
    B->>B: Evaluate service authorization

    B-->>A: Response
```

The service credential must satisfy the receiving
microservice's credential profile and audience contract.

The exact mechanism for issuing recipient-specific
Client Credentials tokens must be validated against
Keycloak configuration.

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

Application-level credential verification remains
required regardless of transport security configuration.

## 7. Mutual TLS Configuration

The proposed architecture supports three service-level
mutual TLS modes.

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

## 11. Certificate Infrastructure

The initial certificate issuance and trust management
mechanism remains an open architectural decision.

Potential approaches include:

- A dedicated internal certificate authority.
- Managed certificate infrastructure.
- Existing organizational PKI.
- Future SPIFFE/SPIRE integration.

The selected approach must address:

- Certificate issuance.
- Certificate identity mapping.
- Private-key protection.
- Certificate expiration.
- Certificate rotation.
- Trust anchor distribution.
- Certificate revocation or replacement.

## 12. Internal Communication Restrictions

Internal communication should follow explicit
service-to-service access policies.

A service must not receive unrestricted access to
all internal endpoints solely because it possesses
a valid OAuth credential.

The receiving service must enforce:

- Expected credential audience.
- Accepted credential category.
- Applicable caller restrictions.
- Required peer authentication.
- Applicable authorization requirements.

## 13. Failure Handling

| Failure | Expected Behavior |
|---|---|
| Invalid service credential | Reject request |
| Incorrect audience | Reject request |
| Expired credential | Reject request |
| Missing required client certificate | Reject connection or request |
| Invalid client certificate | Reject connection |
| Unauthorized peer identity | Reject request |
| Credential authority unavailable | Fail closed when issuance is required |

Required mutual TLS must not be silently downgraded
to unauthenticated client communication.

## 14. Future SPIFFE/SPIRE Integration

SPIFFE/SPIRE may subsequently be introduced to support:

- Workload attestation.
- Cryptographically verifiable workload identities.
- Automated X.509-SVID issuance.
- Automated workload certificate rotation.
- Workload-based mutual TLS.
- Stronger workload-to-credential binding.

SPIFFE/SPIRE would complement the existing Keycloak
human authentication architecture.

It would not replace Keycloak as the human identity
authority.

## 15. Open Decisions

- Initial certificate authority.
- Certificate identity naming convention.
- Certificate rotation strategy.
- Default mutual TLS mode.
- Endpoint-specific peer requirements.
- Sender-constrained credential mechanism.
- Service communication authorization policies.