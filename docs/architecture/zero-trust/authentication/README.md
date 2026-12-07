# Zero-Trust Architecture — Authentication

| Attribute | Value |
|---|---|
| Project | CarZoneAuto |
| Status | Proposed |
| Version | 0.1.0 |
| Jira Reference | TIRE-396 |
| Review Status | Pending |

## 1. Introduction

This proposal defines the authentication architecture of the
CarZoneAuto microservice platform.

The architecture follows Zero-Trust principles, where internal
microservices do not implicitly trust requests based on their
network location or originating component.

The proposed architecture separates external access credentials
from internal access credentials using Keycloak Lightweight
Access Tokens and OAuth 2.0 Token Exchange.

Keycloak serves as the centralized credential authority for
human authentication, service authentication, and internal
credential issuance.

Each protected microservice independently validates the
credentials presented to it before processing a request.

This document series represents an architectural proposal
intended for technical discussion and peer review.

## 2. Objectives

- Eliminate implicit trust between internal microservices.
- Centralize credential issuance through Keycloak.
- Minimize information exposed through external access tokens.
- Separate external and internal authentication boundaries.
- Introduce short-lived, recipient-specific internal credentials.
- Establish authenticated service-to-service communication.
- Enforce independent credential validation at each microservice.
- Support configurable mutual TLS requirements.
- Standardize authentication through a shared security framework.
- Separate authentication from dynamic business authorization.
- Minimize unnecessary custom security infrastructure.

## 3. Architectural Direction

| Component | Responsibility |
|---|---|
| Keycloak | Centralized authentication and credential issuance |
| Apache APISIX | External credential validation, token exchange, and routing |
| Lightweight Access Token | Minimal external access credential |
| OAuth Token Exchange | Internal user credential issuance |
| OAuth Client Credentials | Autonomous service credential issuance |
| Shared Security Framework | Independent downstream security enforcement |
| TLS / mTLS | Transport security and applicable peer authentication |

The initial architecture does not require a custom Internal
Credential Issuer or a separate OAuth authorization server.

## 4. Authentication and Authorization Separation

Authentication credentials establish authenticated identities
and applicable credential restrictions.

They must not contain dynamic business roles, effective
permissions, or resource-specific authorization data.

Business authorization remains the responsibility of the
Identity & Access Service and individual domain services.

The authorization architecture is documented separately
under the authorization directory.

## 5. Document Structure

| Document | Responsibility |
|---|---|
| [01 - Architecture Overview](01-architecture-overview.md) | High-level architecture and request flows |
| [02 - Trust Model and Security Principles](02-trust-model-and-security-principles.md) | Trust boundaries and security invariants |
| [03 - Human and Service Identity](03-human-and-service-identity.md) | Identity models and credential profiles |
| [04 - OAuth Token Exchange](04-oauth-token-exchange.md) | Internal credential issuance and exchange restrictions |
| [05 - mTLS and Service Communication](05-mtls-and-service-communication.md) | Internal communication and transport security |
| [06 - Shared Security Framework](06-shared-security-framework.md) | Reusable microservice security infrastructure |

## 6. Technology Selection

| Technology | Purpose | Status |
|---|---|---|
| Keycloak | OAuth 2.0 / OpenID Connect server | Selected |
| Apache APISIX | API Gateway | Selected |
| Lightweight Access Tokens | External credentials | Proposed |
| Standard Token Exchange V2 | Internal user credentials | Proposed |
| OAuth Client Credentials | Service credentials | Selected |
| JWT / JWS | Signed credential representation | Selected |
| Spring Security | Application security infrastructure | Selected |
| TLS | Transport security | Required |
| mTLS | Mutual peer authentication | Proposed |
| SPIFFE/SPIRE | Workload identity infrastructure | Deferred |

Technology capabilities and configuration requirements must
be validated before implementation.

## 7. Future Enhancements

The architecture should remain extensible to support:

- SPIFFE/SPIRE workload identity infrastructure.
- Automated workload attestation.
- Automated certificate issuance and rotation.
- Sender-constrained access credentials.
- Advanced delegation restrictions.
- Capability attenuation.
- Service mesh integration.

These capabilities are outside the initial implementation
scope unless subsequently approved.

## 8. Review Guidelines

Reviewers should evaluate:

- Architectural assumptions and trust boundaries.
- Credential issuance and verification mechanisms.
- Security guarantees and limitations.
- Technology capabilities.
- Infrastructure complexity.
- Performance implications.
- Failure handling.
- Alternative implementation strategies.

Accepted decisions may subsequently be promoted into
formal Architecture Decision Records (ADRs).

## 9. References

- [NIST SP 800-207](https://csrc.nist.gov/pubs/sp/800/207/final)
- [NIST SP 800-207A](https://csrc.nist.gov/pubs/sp/800/207/a/final)
- [Keycloak Documentation](https://www.keycloak.org/documentation)
- [Keycloak Token Exchange](https://www.keycloak.org/securing-apps/token-exchange)
- [Apache APISIX Documentation](https://apisix.apache.org/docs/)
- [RFC 6749 - OAuth 2.0](https://www.rfc-editor.org/rfc/rfc6749)
- [RFC 7519 - JSON Web Token](https://www.rfc-editor.org/rfc/rfc7519)
- [RFC 8725 - JWT Best Current Practices](https://www.rfc-editor.org/rfc/rfc8725)
- [RFC 8693 - OAuth Token Exchange](https://www.rfc-editor.org/rfc/rfc8693)
- [RFC 8705 - OAuth Mutual TLS](https://www.rfc-editor.org/rfc/rfc8705)
- [RFC 9700 - OAuth Security Best Current Practice](https://www.rfc-editor.org/rfc/rfc9700)

## 10. Disclaimer

This proposal describes an intended security architecture.

It does not constitute a claim of regulatory compliance,
formal security verification, or production readiness.