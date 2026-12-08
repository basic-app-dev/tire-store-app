# Shared Security Framework

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.2.0 |
| Jira Reference | TIRE-420 |

## 1. Purpose

This document defines a reusable security framework
for CarZoneAuto backend microservices.

The framework standardizes internal credential
verification, authenticated principal construction,
SPIRE workload identity validation, transport security enforcement, and
outbound human credential acquisition.

The proposed implementation uses Spring Boot and
Spring Security.

## 2. Objectives

- Eliminate duplicated authentication implementations.
- Standardize internal credential validation.
- Enforce consistent audience restrictions.
- Distinguish human and service credentials.
- Standardize authenticated security contexts.
- Support configurable mutual TLS enforcement.
- Simplify outbound credential acquisition.
- Enforce default-deny security behavior.
- Provide an integration boundary for authorization.

## 3. Deployment Model

The framework is embedded within each participating
microservice as a reusable library or Spring Boot Starter.

It is not deployed as a centralized authentication
microservice.

```mermaid
flowchart TD
    LIB["Shared Security Framework"]

    A["Identity & Access"]
    B["Automotive Operations"]
    C["Automotive Product"]
    D["Store Management"]
    E["Notification"]

    LIB -.->|"Embedded dependency"| A
    LIB -.->|"Embedded dependency"| B
    LIB -.->|"Embedded dependency"| C
    LIB -.->|"Embedded dependency"| D
    LIB -.->|"Embedded dependency"| E
```

Each microservice independently executes the
framework's security enforcement logic.

## 4. Proposed Framework Modules

| Module | Responsibility |
|---|---|
| Credential Verification | Verify JWT signature, issuer, and validity |
| Audience Enforcement | Enforce recipient-specific audience contracts |
| Credential Profile | Distinguish human JWT profiles from SPIFFE service identity |
| Workload Identity | Consume SVID/bundle updates and validate SPIFFE peers |
| Principal Management | Construct authenticated security contexts |
| Caller Restrictions | Enforce applicable OAuth client and peer restrictions |
| Transport Security | Enforce service-level and endpoint-level mTLS |
| Outbound Credentials | Obtain and manage internal access credentials |
| Authorization Integration | Provide authenticated context to authorization components |
| Auto-Configuration | Standardize Spring Boot security configuration |

These modules represent logical responsibilities.

The final package structure and module boundaries
remain subject to implementation review.

## 5. Inbound Authentication Pipeline

Endpoint policy determines required authority; a caller cannot choose a weaker
path by omitting a token. For protected internal requests:

1. Validate mTLS peer trust, SVID profile, validity, and permitted SPIFFE identity.
2. Establish the authenticated workload principal.
3. On INTERNAL_USER endpoints, independently validate the Keycloak JWT signature,
   issuer, lifetime, exact audience, credential profile, and required human claims.
4. Apply caller restrictions and user/service authorization for the operation.
5. Execute business logic only after all requirements pass.

INTERNAL_SERVICE endpoints may use the workload principal without a Keycloak
JWT. Endpoints accepting both authority types need an explicit rule for when
service authority is sufficient; an invalid supplied user token must not be
silently ignored in favor of the service principal. Public endpoints are
explicit exceptions. External JWTs remain invalid for internal user authentication.

## 6. Credential Verification Module

The Credential Verification Module validates Keycloak human JWTs.
SPIFFE certificate verification is handled by the Workload Identity and
Transport Security modules; JWT audience rules do not apply to X.509-SVIDs.

Responsibilities include:

- Trusted issuer allowlisting.
- Trusted JWKS retrieval.
- Signing algorithm restrictions.
- Cryptographic signature verification.
- Expiration verification.
- Applicable not-before validation.
- Required timestamp validation.
- Signing-key rotation support.

Untrusted issuer values must not dynamically determine
arbitrary JWKS endpoints.

Issuer-to-JWKS mappings must originate from trusted
application configuration.

## 7. Audience Enforcement Module

Every microservice accepting INTERNAL_USER JWTs must define its expected
internal user credential audience. SPIRE-only endpoints instead require
explicit peer identity policies.

Illustrative configuration:

```yaml
security:
  credentials:
    audience: automotive-operations-internal
    audience-mode: EXACT
```

The EXACT mode represents the proposed requirement
that the credential audience set contains only the
intended receiving microservice.

A credential containing another audience must not
be accepted under this profile.

The exact Keycloak audience representation must be
validated before implementing this contract.

## 8. Credential Profile Module

The framework distinguishes the following logical
credential categories:

- EXTERNAL_USER
- INTERNAL_USER
- INTERNAL_SERVICE

Internal microservices must reject external user
credentials at protected internal endpoints.

Each endpoint must explicitly define its accepted
internal credential categories.

Human credential classification uses verified claims and trusted configuration.
INTERNAL_SERVICE is established from the validated SPIFFE mTLS peer, not a
Keycloak JWT discriminator. The two authenticated contexts may coexist.

Unverified request headers must not determine
credential classification.

## 9. Principal Management Module

The framework constructs an authenticated principal
after successful credential validation.

Illustrative human principal:

```java
public record HumanPrincipal(
    String issuer,
    String subject,
    AccountType accountType,
    String authorizedParty
) {}
```

Illustrative service principal:

```java
public record ServicePrincipal(
    String spiffeId,
    String trustDomain
) {}
```

Illustrative account classification:

```java
public enum AccountType {
    CUSTOMER,
    EMPLOYEE
}
```

The human principal preserves the canonical verified
issuer and subject pair.

Application-specific customer and employee identifiers
may subsequently be resolved through approved
identity resolution mechanisms.

The ServicePrincipal is created only after SVID and peer validation; these
fields must never be populated from arbitrary request headers.

The principal must not treat the authorized party
claim as proof of the current presenting workload.

## 10. Caller Restrictions Module

The framework enforces applicable restrictions on
OAuth client identities and authenticated peers.

Illustrative endpoint configuration:

```yaml
security:
  endpoints:
    - path: /internal/inventory/reservations/**
      accepted-credentials:
        - INTERNAL_USER
        - INTERNAL_SERVICE

      allowed-spiffe-ids:
        - spiffe://carzoneauto.local/service/automotive-operations

      require-mtls: true
```

This configuration represents a proposed contract.

OAuth client restrictions based on verified JWT
claims and cryptographic peer restrictions must
remain distinguishable.

OAuth client claims alone are insufficient for workload authentication.
SPIRE mTLS is required on these internal paths. The framework checks allowed
peer SPIFFE IDs independently of human token claims and permissions.

## 11. Transport Security Module

The Transport Security Module enforces the applicable
mutual TLS configuration.

Responsibilities include:

- Service-level mutual TLS configuration.
- Authenticated peer extraction.
- Certificate identity verification.
- Endpoint-level peer authentication requirements.
- Invalid security configuration detection.
- Prevention of insecure transport downgrade.

The framework must reject incompatible configurations during startup, including
INTERNAL_SERVICE endpoints without SPIFFE peer enforcement. It must consume
SVID/bundle rotation updates, validate intended server identities on outbound
connections, and implement the approved connection revalidation policy.
A proxy integration requires authenticated peer-context delivery and prevention
of direct bypass; unverified forwarding headers are insufficient.

## 12. Outbound Identity and Human Credential Modules

Separate transport identity from OAuth user delegation:

- A SPIFFE integration consumes workload SVIDs, private keys, and trust bundles
  from the Workload API or a trusted proxy integration. It handles rotation and
  mTLS configuration without exposing keys to business code.
- A human credential provider exchanges a user JWT for the approved downstream
  audience through Keycloak, using independently configured OAuth client authentication.

Illustrative human credential interface:

```java
public interface InternalUserCredentialProvider {
    AccessCredential exchangeUserCredential(
        String subjectToken,
        String targetAudience
    );
}
```

A generic getServiceCredential method returning a Keycloak bearer token is not
part of the SPIRE baseline. Service calls use an authenticated transport client
configured for the expected destination SPIFFE ID. X.509-SVIDs are not
recipient-specific OAuth tokens.

User credential caching, when approved, must isolate issuer, subject-token
identity, exchange client, audience, scope, and profile. Timeouts/retries are
bounded. SPIRE issuance and rotation are managed separately from user-token caches.
Neither authority's outage permits downgrade or forwarding a token to the wrong recipient.

## 13. Outbound Request Pipeline

```mermaid
flowchart TD
    REQUEST["Outbound request"] --> CONTRACT["Resolve approved destination and authority"]
    CONTRACT --> MTLS["SPIRE mTLS: validate expected server SPIFFE ID"]
    MTLS --> TYPE{"Human authority required?"}
    TYPE -->|Yes| EXCHANGE["Keycloak user-token exchange for destination audience"]
    EXCHANGE --> VERIFY["Validate returned internal-user credential"]
    VERIFY --> SEND["Send request over authenticated transport"]
    TYPE -->|No| SEND
```

The receiver always enforces permitted caller SPIFFE identities and endpoint
service authorization. Human-authorized calls also enforce human authorization.
A user token and peer certificate are not automatically cryptographically bound;
any stronger binding requirement needs a separately validated mechanism.

## 14. Authorization Integration

The Shared Security Framework establishes an
authenticated security context.

It provides the verified principal and applicable
request context to the authorization layer.

The authentication framework must not treat JWT
business role claims as authoritative authorization data.

System-level roles and permissions are owned by the
Identity & Access Service.

Resource-specific authorization remains the responsibility
of the applicable domain service.

The detailed authorization evaluation, caching,
synchronization, and consistency mechanisms are
defined separately.

## 15. Auto-Configuration

The framework should provide standardized Spring Boot
auto-configuration.

Illustrative configuration:

```yaml
security:
  credentials:
    audience: automotive-operations-internal
    audience-mode: EXACT

    trusted-issuers:
      - issuer: ${CUSTOMER_ISSUER}
        jwks-uri: ${CUSTOMER_JWKS_URI}

      - issuer: ${EMPLOYEE_ISSUER}
        jwks-uri: ${EMPLOYEE_JWKS_URI}

  transport:
    mtls:
      mode: REQUIRED

  workload-identity:
    provider: SPIRE
    trust-domain: carzoneauto.local
    # Integration-specific Workload API/proxy settings remain to be defined.

  public-endpoints:
    - /actuator/health

  endpoints:
    - path: /api/v1/**
      accepted-credentials:
        - INTERNAL_USER
      require-mtls: true

    - path: /internal/**
      accepted-credentials:
        - INTERNAL_USER
        - INTERNAL_SERVICE
      require-mtls: true
```

This configuration illustrates the intended framework
configuration model.

It is not existing Spring Boot configuration or an
approved production endpoint policy.

Actual endpoint rules must be defined according to
the microservice's API contracts.

## 16. Security Observability

The framework should expose standardized security
metrics and structured security events.

Potential metrics include:

- Successful credential validations.
- Failed credential validations.
- Audience mismatch count.
- Credential expiration failures.
- Token exchange latency.
- Outbound credential cache hit ratio.
- Peer authentication failures.
- Authentication processing latency.

Security events must not expose raw access tokens,
refresh tokens, client secrets, or private keys.

Sensitive identity information must be minimized.

## 17. Testing Requirements

The framework must provide reusable security tests
covering:

- Valid internal user credentials.
- Valid SPIRE mTLS service principals without a Keycloak service JWT.
- Unauthorized workload registration/identity acquisition rejection.
- Incorrect SPIFFE peer identities and untrusted bundles.
- SVID rotation, trust-bundle rollover, and connection lifetime enforcement.
- SPIRE/Agent outages with and without usable credentials.
- Required human JWT rejection despite valid workload identity.
- No fallback from invalid user JWTs to service-only authority.
- Proxy identity spoofing and direct-bypass rejection.
- Invalid signatures.
- Untrusted issuers.
- Expired credentials.
- Incorrect audiences.
- Unexpected additional audiences.
- External credential rejection.
- Missing required identity claims.
- Human and service credential separation.
- Unauthorized OAuth client restrictions.
- Required mutual TLS enforcement.
- Invalid certificate handling.
- Invalid security configuration.
- Signing-key rotation.
- Credential authority outages.
- Outbound token exchange failures.
- Credential cache isolation.
- Default-deny endpoint behavior.

## 18. Implementation Constraints

The framework must not:

- Trust requests solely because they originate
  from the internal network.
- Accept arbitrary issuer or JWKS endpoints.
- Automatically forward incoming tokens downstream.
- Treat OAuth client claims as proof of possession.
- Embed dynamic business permissions into credentials.
- Bypass security enforcement during infrastructure
  outages.
- Require a centralized authentication service call
  for every locally verifiable internal JWT.

## 19. Open Decisions

- Final Java package structure.
- Spring Boot Starter module organization.
- Credential profile implementation.
- OAuth client authentication strategy.
- Outbound credential cache implementation.
- SPIRE Workload API or proxy integration and credential lifecycle.
- Workload selectors, trust domain, and peer policy configuration.
- Authorization integration contract.
- Framework versioning and distribution strategy.