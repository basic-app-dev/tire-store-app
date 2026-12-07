# Human and Service Identity

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.1.0 |
| Jira Reference | TIRE-396 |

## 1. Purpose

This document defines the human and service identity
models used throughout the authentication architecture.

It establishes the intended credential categories,
identity representations, and claim requirements.

## 2. Identity Authority

Keycloak serves as the centralized identity and
credential authority.

Keycloak is responsible for:

- Human authentication.
- Human session management.
- OAuth client authentication.
- External access credential issuance.
- Internal user credential issuance.
- Internal service credential issuance.
- Credential signing and signing-key management.

Keycloak is not responsible for managing CarZoneAuto
business roles and permissions.

## 3. Human Identity

The platform maintains two human identity populations:

- Customers.
- Employees.

The existing dual-realm architecture is preserved.

| Realm | Identity Population |
|---|---|
| carzoneauto-external | Customers |
| carzoneauto-internal | Employees |

Each realm maintains its own authentication policies,
OAuth client registrations, sessions, and signing keys.

The canonical external human identity is represented
by the verified issuer and subject pair:

    (iss, sub)

The Identity & Access Service maps this identity to
the corresponding application customer or employee.

A Keycloak subject must not automatically be treated
as an application database identifier.

## 4. Service Identity

Each participating service should have an independently
registered confidential OAuth client.

Illustrative OAuth client identifiers include:

| Component | OAuth Client |
|---|---|
| API Gateway | apisix-gateway |
| Identity & Access | identity-access-service |
| Automotive Operations | automotive-operations-service |
| Automotive Product | automotive-product-service |
| Store Management | store-management-service |
| Notification | notification-service |

OAuth clients must receive only the credential issuance
and exchange authority required by their responsibilities.

OAuth client identity represents a registered logical
service identity.

It does not inherently establish an attested workload
instance or the current presenting network peer.

## 5. Credential Categories

The architecture distinguishes three access credential
categories.

| Category | Purpose |
|---|---|
| EXTERNAL_USER | External API access |
| INTERNAL_USER | Internal operations requiring human identity |
| INTERNAL_SERVICE | Operations executed under service authority |

These categories represent logical credential profiles.

The exact claim or combination of claims used to
distinguish them must be validated against Keycloak.

## 6. External User Credential

### 6.1 Format

The external user credential is a Keycloak Lightweight
Access Token.

A Lightweight Access Token remains a signed JWT.

It contains fewer claims than a regular Keycloak
access token.

It is not an opaque reference token.

### 6.2 Intended Claims

| Claim | Purpose |
|---|---|
| iss | Identify the trusted Keycloak realm |
| aud | Identify the external API audience |
| azp | Identify the authorized OAuth client |
| iat | Credential issuance time |
| exp | Credential expiration |
| jti | Credential identifier |
| sid | Session identifier, where applicable |
| typ | Applicable token type |

Additional mandatory Keycloak claims may remain present.

The exact claim set must be determined through
configuration and integration testing.

### 6.3 Illustrative Payload

```json
{
  "iss": "https://auth.carzoneauto.com/realms/carzoneauto-internal",
  "aud": "apisix-gateway",
  "azp": "employee-web",
  "typ": "Bearer",
  "iat": 1796652000,
  "exp": 1796652300,
  "jti": "external-token-001",
  "sid": "session-001"
}
```

This payload illustrates the intended minimal external
credential profile.

It does not represent confirmed Keycloak output.

### 6.4 Excluded Information

The external credential should exclude:

- Internal microservice audiences.
- Dynamic business roles.
- Effective business permissions.
- Store assignments.
- Resource-specific access information.
- Unnecessary personal information.

### 6.5 Lifetime

The proposed external access token lifetime is
five minutes.

The existing human session and refresh token policies
remain independently applicable.

## 7. Internal User Credential

### 7.1 Format

The internal user credential is a signed JWT issued
through OAuth 2.0 Token Exchange.

It represents an authenticated human identity within
an approved internal communication context.

### 7.2 Intended Claims

| Claim | Purpose |
|---|---|
| iss | Identify the trusted Keycloak realm |
| sub | Identify the authenticated human subject |
| aud | Identify the intended microservice |
| azp | Identify the applicable authorized OAuth client |
| account_type | Distinguish customer and employee identity |
| iat | Credential issuance time |
| exp | Credential expiration |
| jti | Credential identifier |

A dedicated credential profile claim may be introduced
if required and reliably supported by Keycloak.

The account classification must be consistent with
the trusted issuer and server-controlled configuration.

### 7.3 Illustrative Payload

```json
{
  "iss": "https://auth.carzoneauto.com/realms/carzoneauto-internal",
  "sub": "employee-keycloak-subject",
  "aud": "automotive-operations-internal",
  "azp": "apisix-gateway",
  "account_type": "EMPLOYEE",
  "iat": 1796652000,
  "exp": 1796652030,
  "jti": "internal-token-001"
}
```

The authorized party claim does not independently prove
the identity of the current request sender.

### 7.4 Excluded Information

The internal user credential must not contain:

- Business role assignments.
- Effective business permissions.
- Store-scoped permission assignments.
- Resource ownership information.
- Dynamic authorization decisions.

The internal credential establishes identity rather
than carrying a complete authorization state.

### 7.5 Lifetime

The proposed internal user credential lifetime is
between 30 and 60 seconds.

The exact lifetime must be determined through
security and performance evaluation.

The credential must remain within the applicable
underlying authentication validity limits.

## 8. Internal Service Credential

### 8.1 Format

The internal service credential is a signed JWT
obtained through OAuth 2.0 Client Credentials (or depends on whether Peter implements SPIRE instead for service-to-service communication!!!!)

It represents an authenticated OAuth service account
rather than a human user.

### 8.2 Illustrative Payload

```json
{
  "iss": "https://auth.carzoneauto.com/realms/carzoneauto-internal",
  "sub": "service-account-subject",
  "aud": "automotive-product-internal",
  "azp": "automotive-operations-service",
  "iat": 1796652000,
  "exp": 1796652030,
  "jti": "service-token-001"
}
```

The exact service account subject and credential
profile must be verified against Keycloak.

A service credential must not contain an account
classification that incorrectly identifies it as
a customer or employee.

### 8.3 Intended Usage

Service credentials are intended for:

- Scheduled background processing.
- Automated inventory reconciliation.
- Notification delivery.
- Internal maintenance operations.
- Approved service-authorized business workflows.

Service credentials must not be used to bypass
required human authorization.

## 9. Credential Comparison

| Property | External User | Internal User | Internal Service |
|---|---|---|---|
| Issuer | Keycloak | Keycloak | Keycloak |
| Format | Lightweight JWT | JWT | JWT |
| Identity | Human | Human | Service account |
| Audience | API Gateway | Microservice | Microservice |
| Issuance | OIDC login | Token Exchange | Client Credentials |
| Business roles | No | No | No |
| Business permissions | No | No | No |
| External exposure | Permitted | Prohibited | Prohibited |

## 10. Keycloak Claim Configuration

Keycloak Client Scopes and Protocol Mappers should
be used to configure the required credential profiles.

Configuration must ensure that:

- The external audience is included in lightweight tokens.
- Internal audiences are not exposed through external tokens.
- Required human identity claims appear in internal tokens.
- Business role claims are excluded.
- Business permission claims are excluded.
- Service credentials remain distinguishable from human credentials.

Keycloak infrastructure-level roles may remain available
for administrative and OAuth-related responsibilities.

Such roles must not become the source of business
authorization decisions.

## 11. Future Workload Identity

SPIFFE/SPIRE may be introduced in a future phase to
establish cryptographically verifiable workload identities.

Potential capabilities include:

- Workload attestation.
- SPIFFE identity documents.
- Automated certificate issuance.
- Automated certificate rotation.
- Workload-based mutual TLS.
- Stronger credential-to-workload binding.

The current OAuth client identity model should remain
compatible with this future extension.

## 12. Open Decisions

- Exact lightweight token claim set.
- Internal credential profile discriminator.
- OAuth client authentication method.
- Realm-specific service client registration.
- Internal credential lifetime.
- Service credential lifetime.
- Claim mapper configuration.
- Signing algorithm and key rotation policies.