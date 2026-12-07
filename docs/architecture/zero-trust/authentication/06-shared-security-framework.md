# Shared Security Framework

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.1.0 |
| Jira Reference | TIRE-396 |

## 1. Purpose

This document defines a reusable security framework
for CarZoneAuto backend microservices.

The framework standardizes internal credential
verification, authenticated principal construction,
transport security enforcement, and outbound
credential acquisition.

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
| Credential Profile | Distinguish external, internal user, and service credentials |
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

```mermaid
flowchart TD
    REQUEST["Incoming Request"]

    EXTRACT["Credential Extraction"]
    VERIFY["Signature and Issuer Verification"]
    TIME["Credential Lifetime Validation"]
    PROFILE["Credential Profile Validation"]
    AUD["Strict Audience Enforcement"]
    CLAIMS["Required Claim Validation"]
    CALLER["Caller and Peer Restrictions"]
    PRINCIPAL["Authenticated Principal"]
    AUTHZ["Authorization Integration"]
    BUSINESS["Business Logic"]

    REQUEST --> EXTRACT
    EXTRACT --> VERIFY
    VERIFY --> TIME
    TIME --> PROFILE
    PROFILE --> AUD
    AUD --> CLAIMS
    CLAIMS --> CALLER
    CALLER --> PRINCIPAL
    PRINCIPAL --> AUTHZ
    AUTHZ --> BUSINESS
```

Any failed security requirement must terminate
protected request processing.

## 6. Credential Verification Module

The Credential Verification Module validates
cryptographically signed access credentials.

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

Every microservice must define its expected
internal credential audience.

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

Credential classification must be based on verified
claims and trusted configuration.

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
    String issuer,
    String subject,
    String clientId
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

      allowed-oauth-clients:
        - automotive-operations-service

      require-mtls: true
```

This configuration represents a proposed contract.

OAuth client restrictions based on verified JWT
claims and cryptographic peer restrictions must
remain distinguishable.

Where the endpoint requires authenticated workload
identity, OAuth client claims alone are insufficient.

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

The framework must reject incompatible configurations
during application startup.

## 12. Outbound Credential Module

The Outbound Credential Module standardizes credential
acquisition for internal service communication.

It supports two logical operations:

- Obtain a recipient-specific service credential.
- Exchange a user credential for a downstream recipient.

Illustrative interface:

```java
public interface InternalCredentialProvider {

    AccessCredential getServiceCredential(
        String targetAudience
    );

    AccessCredential exchangeUserCredential(
        String subjectToken,
        String targetAudience
    );
}
```

The module must enforce approved downstream audience
configuration.

It must not automatically forward incoming access
credentials to unintended recipients.

Potential responsibilities include:

- OAuth client authentication.
- Keycloak token endpoint invocation.
- Token exchange.
- Client Credentials requests.
- Credential expiration management.
- Controlled credential caching.
- Concurrent request coalescing.
- Bounded retries and timeouts.

The exact implementation depends on validated
Keycloak capabilities.

## 13. Outbound Request Pipeline

```mermaid
flowchart TD
    REQUEST["Outbound Service Request"]

    TARGET["Resolve Approved Target Audience"]
    TYPE["Determine Required Credential Category"]

    USER["OAuth Token Exchange"]
    SERVICE["OAuth Client Credentials"]

    VALIDATE["Validate Obtained Credential"]
    ATTACH["Attach Internal Credential"]
    SEND["Send Secured Request"]

    REQUEST --> TARGET
    TARGET --> TYPE

    TYPE -->|"Human authority required"| USER
    TYPE -->|"Service authority required"| SERVICE

    USER --> VALIDATE
    SERVICE --> VALIDATE

    VALIDATE --> ATTACH
    ATTACH --> SEND
```

The required credential category must be determined
by the approved communication contract rather than
arbitrary caller-supplied input.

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
      mode: OPTIONAL

  public-endpoints:
    - /actuator/health

  endpoints:
    - path: /api/v1/**
      accepted-credentials:
        - INTERNAL_USER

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
- Valid internal service credentials.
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
- Certificate infrastructure integration.
- Authorization integration contract.
- Framework versioning and distribution strategy.