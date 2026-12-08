# Zero-Trust Architecture Overview

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.2.0 |
| Jira Reference | TIRE-420 |

## 1. Introduction

The proposed Zero-Trust Architecture establishes explicit
authentication boundaries between external clients, the
API Gateway, and internal microservices.

Instead of exposing regular access tokens containing
unnecessary identity information to external applications,
the architecture uses Keycloak Lightweight Access Tokens
as external credentials.

After validating an external credential, the API Gateway
invokes Keycloak through OAuth 2.0 Token Exchange to obtain
a restricted internal access credential.

Internal credentials are intended to be short-lived,
recipient-specific, and independently verifiable.

Keycloak issues human OAuth credentials. SPIRE separately attests workloads
and issues the X.509-SVIDs used for internal mTLS authentication.

## 2. High-Level Architecture

```mermaid
flowchart TD
    CLIENT["Client"]
    KC["Keycloak"]
    FE["Frontend"]
    GW["APISIX API Gateway"]

    subgraph SERVICE["Destination Microservice"]
        SECURITY["Shared Security Framework"]
        AUTHZ["Authorization Layer"]
        BUSINESS["Business Logic"]

        SECURITY --> AUTHZ
        AUTHZ --> BUSINESS
    end

    CLIENT -->|"1. Sign in"| KC
    KC -->|"2. Lightweight Access Token"| FE
    FE -->|"3. Authenticated API Request"| GW

    GW -->|"4. Validate External Token"| GW

    GW -->|"5. OAuth Token Exchange"| KC
    KC -->|"6. Short-lived Internal JWT"| GW

    GW -->|"7. Forward Request with Internal JWT"| SECURITY
```

The architecture uses the same Keycloak deployment for
external and internal credential issuance.

OAuth 2.0 Token Exchange represents a protocol operation
performed by Keycloak rather than a separate service.

The frontend component represents the application boundary
without prescribing a particular token-management pattern.

## 3. End-to-End Authentication Flow

### Step 1 — Client Authentication

A customer or employee initiates authentication through
the frontend application.

The application integrates with Keycloak using OpenID
Connect.

Keycloak authenticates the user according to the applicable
identity realm, authentication flow, and security policies.

The existing separation between customer and employee
identity realms is preserved.

### Step 2 — Lightweight Access Token Issuance

After successful authentication, Keycloak issues a
Lightweight Access Token.

A Lightweight Access Token remains a signed JWT but
contains a reduced set of claims.

The external token contains the information required for:

- External credential validation.
- Session-related identification.
- Intended audience verification.
- Subsequent OAuth Token Exchange.

The external token should not expose:

- Internal microservice audiences.
- Dynamic business roles.
- Effective business permissions.
- Employee store assignments.
- Resource-specific authorization information.
- Unnecessary personal information.

The exact external credential profile is defined in
the human and service identity proposal.

### Step 3 — Authenticated API Request

The frontend initiates an authenticated API request to
the Apache APISIX API Gateway.

The request presented to the gateway contains the
external Lightweight Access Token.

The gateway serves as the primary external authentication
boundary of the backend platform.

### Step 4 — External Credential Validation

APISIX independently validates the external credential.

Validation includes:

- Cryptographic signature verification.
- Trusted issuer verification.
- Expected audience verification.
- Expiration verification.
- Required claim validation.
- Approved OAuth client restrictions.
- External credential profile verification.

The gateway removes untrusted identity propagation
headers supplied by external clients.

Invalid credentials are rejected before reaching
internal microservices.

After successful validation, the gateway resolves the
destination microservice using trusted routing configuration.

### Step 5 — OAuth Token Exchange

The API Gateway invokes the appropriate Keycloak realm's
token endpoint using OAuth 2.0 Token Exchange.

The gateway authenticates itself as an approved
confidential OAuth client.

The exchange request includes:

- The original Lightweight Access Token.
- The authenticated gateway client.
- The requested internal audience.
- The requested token type.
- Applicable scope restrictions.

Keycloak validates the original credential and the
gateway's authority to perform the requested exchange.

The requested audience must be determined by trusted
gateway routing configuration.

External clients must not directly control the requested
internal audience.

### Step 6 — Internal JWT Issuance

Keycloak issues a restricted internal access token.

The internal token is intended to contain sufficient
information for the receiving microservice to independently
establish the authenticated principal.

The internal credential must be:

- Cryptographically signed.
- Short-lived.
- Recipient-specific.
- Independently verifiable.
- Restricted to an approved credential profile.

An illustrative internal credential payload is:

```json
{
  "iss": "https://auth.carzoneauto.com/realms/carzoneauto-internal",
  "sub": "employee-keycloak-subject",
  "aud": "automotive-operations-internal",
  "azp": "carzoneauto-api",
  "account_type": "EMPLOYEE",
  "iat": 1796652000,
  "exp": 1796652030
}
```

This payload represents a proposed credential contract,
not confirmed Keycloak output.

The internal JWT is not intended to contain the complete
set of claims available within Keycloak.

It contains only the claims required by the internal
authentication architecture.

Dynamic business roles and permissions remain excluded.

### Step 7 — Internal Request Forwarding

The API Gateway receives the exchanged internal JWT
from Keycloak.

The gateway replaces the original external access
credential with the internal credential.

The request is forwarded to the intended microservice
over SPIRE-authenticated mutual TLS, with the expected destination
SPIFFE identity verified by the gateway.

The internal credential must not be returned to the
external frontend.

### Step 8 — Independent Downstream Authentication

The receiving microservice processes the request through
the Shared Security Framework.

The framework independently verifies:

- Credential signature.
- Trusted issuer.
- Credential expiration.
- Required credential profile.
- Required identity claims.
- Exact intended audience.
- Applicable OAuth client restrictions.
- Applicable transport security requirements.

The microservice must not accept an external access
credential as a substitute for an internal credential.

A credential issued for another microservice must
also be rejected.

After successful verification, the framework establishes
an authenticated security context.

### Step 9 — Authorization

The authenticated request proceeds to the authorization
layer.

Authorization determines whether the authenticated
principal may perform the requested operation.

System-level permissions and resource-level policies
are evaluated independently of credential issuance.

The detailed authorization architecture is defined
in the separate authorization proposal.

### Step 10 — Business Execution

The receiving microservice executes the requested
business operation only after all applicable security
requirements have been satisfied.

The response is returned through the API Gateway.

## 4. Authentication Sequence Diagram

```mermaid
sequenceDiagram
    actor U as User
    participant F as Frontend
    participant K as Keycloak
    participant G as APISIX
    participant S as Microservice

    U->>F: Initiate sign-in
    F->>K: OpenID Connect authentication
    K-->>F: Lightweight Access Token

    U->>F: Perform operation
    F->>G: API request with lightweight token

    G->>G: Validate external credential

    alt Invalid external credential
        G-->>F: Reject request
    else Valid external credential
        G->>G: Resolve destination audience

        G->>K: OAuth Token Exchange

        K->>K: Authenticate gateway client
        K->>K: Validate subject token
        K->>K: Enforce exchange restrictions

        alt Exchange rejected
            K-->>G: Exchange failure
            G-->>F: Reject request
        else Exchange successful
            K-->>G: Short-lived internal JWT

            G->>S: Forward request with internal JWT

            S->>S: Independently validate credential
            S->>S: Verify intended audience
            S->>S: Establish authenticated principal

            alt Authentication failed
                S-->>G: Reject request
            else Authentication succeeded
                S->>S: Evaluate authorization

                alt Authorization denied
                    S-->>G: Access denied
                else Authorization granted
                    S->>S: Execute business operation
                    S-->>G: Response
                end
            end

            G-->>F: Response
        end
    end

    F-->>U: Operation result
```

## 5. External and Internal Human Credentials

| Property | External Credential | Internal Credential |
|---|---|---|
| Issuer | Keycloak | Keycloak |
| Format | Lightweight JWT | Restricted regular JWT |
| Intended consumer | API Gateway | Specific microservice |
| Audience | External API boundary | Recipient-specific service |
| Lifetime | External token policy | Short-lived internal policy |
| Human identity information | Minimal | Required identity claims |
| Internal service information | Excluded | Intended recipient |
| Business roles | Excluded | Excluded |
| Business permissions | Excluded | Excluded |
| Issuance | OpenID Connect | OAuth Token Exchange |

Both credential categories may be issued by the same
Keycloak realm.

Therefore, issuer and signature validation alone are
insufficient to distinguish external and internal credentials.

Distinct credential validation profiles must be enforced.

## 6. Internal Communication Models

### 6.1 User-Initiated Communication

A microservice performs an operation that requires the
authority of an authenticated human user.

The calling microservice obtains a new recipient-specific
credential through an approved token exchange mechanism.

The original human identity must remain verifiable.

The exact multi-hop exchange mechanism remains subject
to Keycloak capability validation.

### 6.2 Autonomous Service Communication

Service-authorized operations use SPIRE-issued X.509-SVIDs for mutual TLS.
Both parties verify the expected SPIFFE peer identity. The receiver maps the
verified caller identity to endpoint-specific service authorization.
A Keycloak service JWT is not required by this baseline.

User-authorized internal calls also use SPIRE mTLS, while retaining the
recipient-specific Keycloak user JWT. Service identity cannot substitute
for human authority on endpoints requiring a user.

## 7. Component Responsibilities

| Component | Responsibility |
|---|---|
| Frontend | Initiate authentication and API requests |
| Keycloak | Authenticate users and exchange clients; issue human OAuth credentials |
| SPIRE | Attest workloads; issue and rotate workload SVIDs and distribute trust bundles |
| APISIX | Validate external credentials, exchange tokens, route requests |
| Shared Security Framework | Independently authenticate internal requests |
| Authorization Layer | Evaluate applicable access policies |
| Microservice | Execute authorized business operations |

## 8. SPIRE Workload Identity Infrastructure

SPIRE is included in the internal-service design. SPIRE Server and Agents
attest workloads and supply short-lived X.509-SVIDs through the Workload API.
Service-only endpoints establish INTERNAL_SERVICE principals through mTLS;
the human JWT pipeline remains applicable to INTERNAL_USER operations.

This replaces the earlier deferred-SPIRE / Keycloak Client Credentials baseline.
Deployment topology, attestors, registration selectors, trust domain, application
integration, and certificate/connection lifecycle require validation before rollout.

## 9. Open Architectural Decisions

- Lightweight Access Token claim configuration.
- Environment-specific issuer URLs and frontend client provisioning (gateway audience is carzoneauto-api).
- Internal credential lifetime.
- Strict internal audience enforcement.
- Internal credential profile differentiation.
- Multi-hop token exchange.
- APISIX token exchange integration.
- Internal credential caching.
- OAuth client authentication mechanisms.
- SPIRE topology, trust domain, attestors, workload registration and mTLS integration.
- Sender-constrained access credentials.

These decisions must be validated before implementation.