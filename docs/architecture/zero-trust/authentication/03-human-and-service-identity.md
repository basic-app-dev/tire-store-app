# Human and Service Identity

| Attribute | Value |
|---|---|
| Status | Proposed |
| Version | 0.2.0 |
| Jira Reference | TIRE-420 |

## 1. Purpose

This document defines the human and service identity
models used throughout the authentication architecture.

It establishes the intended credential categories,
identity representations, and claim requirements.

## 2. Identity Authority

Keycloak is the human identity and OAuth credential authority.
SPIRE is the workload identity authority for internal service communication.

Keycloak is responsible for:

- Human authentication.
- Human session management.
- OAuth client authentication.
- External access credential issuance.
- Internal user credential issuance.
- Authentication of OAuth clients requesting user-token exchange.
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

SPIRE attests nodes and workloads and issues SPIFFE identities according to
administratively controlled registration policies. A service uses the SPIFFE
Workload API to obtain its X.509-SVID, private key, and trust bundles.

Illustrative identities (the trust domain and selectors remain to be finalized):

| Component | SPIFFE ID |
|---|---|
| API Gateway | spiffe://carzoneauto.local/service/apisix-gateway |
| Automotive Operations | spiffe://carzoneauto.local/service/automotive-operations |
| Automotive Product | spiffe://carzoneauto.local/service/automotive-product |
| Notification | spiffe://carzoneauto.local/service/notification |

A service identity is assigned through attestation and registration, not an
HTTP header or a service's self-declared name. The receiving service must
validate the peer SVID and authorize the exact SPIFFE ID for the operation.

Services and the gateway that exchange human tokens also need independently
registered Keycloak OAuth clients. That OAuth registration is separate from
SPIRE workload identity; neither automatically substitutes for the other.
SPIRE mTLS does not automatically authenticate a client to Keycloak's token
endpoint without an explicitly supported and configured integration.

## 5. Credential Categories

The architecture distinguishes three access credential
categories.

| Category | Purpose |
|---|---|
| EXTERNAL_USER | External API access |
| INTERNAL_USER | Internal operations requiring human identity |
| INTERNAL_SERVICE | Operations executed under service authority |

These are logical authentication categories, not three JWT formats.
EXTERNAL_USER and INTERNAL_USER are Keycloak JWT profiles. INTERNAL_SERVICE
is an authenticated SPIFFE workload principal established through mTLS.
The exact human JWT discriminators still require Keycloak validation.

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
  "aud": "carzoneauto-api",
  "azp": "employee-web",
  "typ": "Bearer",
  "credential_type": "EXTERNAL_USER",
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

### 6.6 External-human edge contract implemented in TIRE-245

For the session-backed login and refresh flows, require `credential_type=EXTERNAL_USER`,
payload `typ=Bearer`, exact audience `{carzoneauto-api}`, approved realm-specific `azp`,
nonblank `sid` and `jti`, integral `iat`/`exp`, positive lifetime at most 300 seconds,
and valid signature/issuer/time checks including `nbf` when present. `iat` may be
at most 30 seconds ahead; expired tokens have no grace. `sub` and `account_type`
remain optional in the lightweight token. Sessionless flows require a separate contract.

Frontend clients are customer-web/customer-mobile in the customer realm and
employee-web/employee-mobile in the employee realm. Local test clients are explicit
local-only exceptions. The end-user scope's hardcoded marker is included only in
access/lightweight tokens, not ID tokens. Frontend clients must not enable service
accounts or token exchange; the external scope must not be assigned to service or
exchange clients. These issuance restrictions and the gateway checks work together.

Keep `carzoneauto-api` as both the gateway audience and its intended OAuth client ID.
Temporary gateway clients using this ID successfully exchanged real lightweight
tokens in Keycloak 26.8.2 in both realms. The earlier `apisix-gateway` audience was
illustrative and is superseded for this contract. Persistent exchange provisioning
remains separate implementation work.

This section supersedes the earlier external `sub`/`account_type` requirements in
P11-DEC-11 for this ZTA profile; business identity remains resolvable from the exchanged
internal user token. It does not finalize all internal-user claims or SPIRE integration.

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
  "azp": "carzoneauto-api",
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

### 8.1 Baseline: X.509-SVID mutual TLS

INTERNAL_SERVICE uses a short-lived X.509-SVID issued by SPIRE. It carries the
service's SPIFFE ID and proves possession of the corresponding private key
during mTLS. A Keycloak Client Credentials JWT is not required for an approved
service-only endpoint under this profile.

Both peers validate the certificate chain against trusted SPIFFE bundles,
certificate validity and SVID profile, and the expected peer SPIFFE identity.
The caller verifies the intended destination service; the receiver checks
allowed calling identities and endpoint-specific service authorization.

X.509-SVIDs have no OAuth `aud` claim and are not minted per destination.
Recipient restriction is enforced through expected-server identity validation
and receiver-side caller policy, not a fictional audience field on the certificate.

### 8.2 Human and service authority

A service principal contains a verified SPIFFE ID and authenticated connection
context. It must not be classified as CUSTOMER or EMPLOYEE, or interpreted as
an application user identifier. Service authentication grants no business
permissions by itself.

Endpoints requiring human authority additionally require a valid recipient-specific
INTERNAL_USER JWT. An mTLS-authenticated service must not bypass that requirement.

### 8.3 Lifecycle and alternative formats

SPIRE supplies workload credentials and trust-bundle updates through the Workload
API. Integrations must consume rotation updates, replace credentials without
insecure fallback, and define connection lifetime/revalidation behavior.
Exact SVID lifetimes and rotation/connection policies remain open decisions.

JWT-SVIDs may be evaluated for integrations where mTLS is unsuitable. They are
not the baseline or a fallback on mTLS failure. Adoption requires a separate
contract for audience, trust-bundle verification, expiry, replay exposure, and
transport protection. No JWT-SVID support is claimed by this proposal.

## 9. Credential Comparison

| Property | External User | Internal User | Internal Service |
|---|---|---|---|
| Authority | Keycloak | Keycloak | SPIRE |
| Format | Lightweight JWT | JWT | X.509-SVID over mTLS |
| Identity | Human session | Human | Workload SPIFFE ID |
| Recipient control | Gateway audience | Exact microservice audience | Expected peer identities and endpoint policy |
| Issuance | OIDC login | Token Exchange | Workload attestation / Workload API |
| Business roles/permissions | Excluded | Excluded | Not encoded as application authorization |
| External API acceptance | Permitted under external profile | Rejected | Rejected |

Internal user-authorized calls carry both the user JWT and SPIRE mTLS identity.
The JWT proves human context; mTLS proves the connecting workload. These must
be checked independently and combined according to the endpoint's policy.

## 10. Keycloak Claim Configuration

Keycloak Client Scopes and Protocol Mappers should
be used to configure the required credential profiles.

Configuration must ensure that:

- The external audience is included in lightweight tokens.
- Internal audiences are not exposed through external tokens.
- Required human identity claims appear in internal tokens.
- Business role claims are excluded.
- Business permission claims are excluded.
- Keycloak human token profiles remain distinct from SPIRE workload identities.

Keycloak infrastructure-level roles may remain available
for administrative and OAuth-related responsibilities.

Such roles must not become the source of business
authorization decisions.

## 11. SPIRE Integration Requirements

Introduce SPIRE Server and node Agents, node/workload attestation, registration
policies, protected Workload API access, trust-bundle distribution, and credential
rotation. Choose direct Spring integration or an explicitly trusted proxy integration.
If a proxy terminates mTLS, the application must have an authenticated, non-spoofable
way to receive the peer identity, and direct bypass must be prevented.

Keycloak remains responsible for humans and user-token exchange. SPIRE does not
replace user delegation or the Identity & Access service's business authorization.

## 12. Open Decisions

- Additional external sessionless flows, if introduced.
- Internal credential profile discriminator.
- OAuth client authentication method.
- Realm-specific OAuth client registration for user-token exchange.
- Internal credential lifetime.
- SPIFFE trust domain, workload selectors, and registration ownership.
- SVID lifetime, rotation, trust-bundle rollover, and connection revalidation.
- Direct application versus trusted proxy integration.
- Claim mapper configuration.
- Signing algorithm and key rotation policies.