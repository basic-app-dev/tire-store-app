# Trust model and security principles

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

Assume attackers can supply arbitrary HTTP headers, steal a bearer credential
or control a service with a legitimate workload certificate. A private network
address, successful earlier hop or trace ID grants no permissions.

## Enforcement boundaries

| Boundary | Required controls |
|---|---|
| Client to APISIX | HTTPS, normalized route matching, explicit public exceptions and validation of every protected request. |
| Gateway to sidecar | Pod-local interface, constrained inputs and a trusted route-to-operation mapping. |
| Gateway Pod to issuer | Authenticated mesh caller plus independently validated source JWT and issuer-side grant policy. |
| Gateway or service to backend | Authorized immediate peer, endpoint-specific credential requirements and local business checks. |

Strip client-supplied `X-User-Id`, `X-Customer-Id`, `X-Employee-Id`,
`X-Store-ID`, `X-Account-Type` and internal credential headers before forwarding.
Block public access to `/internal/**` and `/api/v1/identity/validate-access`,
including equivalent normalized paths. Treat correlation headers as untrusted
diagnostic data. Never derive identity, permissions or store membership from them.

## Compromise containment

- The issuer grants only authority supported by the source identity and trusted
  policy. Limit its callers and isolate the root signing key. A compromised
  gateway can still abuse cached parents or request grants for credentials it holds.
- Narrow authority before handing it to a less privileged recipient. A compromised
  recipient may keep its input and skip any voluntary attenuation.
- Require each recipient to reject an overly broad or mismatched grant when
  its endpoint requires explicit resource constraints. Verify current ownership
  even when the signed resource identifier matches.
- Enforce replay protection at the mutation boundary. A valid signature, short
  expiry or successful mTLS handshake cannot prevent duplicate execution.

## Failure contract

| Condition | Handling |
|---|---|
| Missing, invalid or expired required credential | Reject authentication (HTTP 401 where applicable). |
| Valid identity but insufficient authority | Deny (403). A blocked internal route may instead return 404. |
| Peer authentication or mesh policy failure | Refuse the connection or request before business processing. |
| Required issuer unavailable on a miss, or verifier unavailable | Fail closed. Return 503 for a known dependency outage where appropriate. |
| Invalid child, wrong recipient or unsupported constraints | Reject. Never retry with the parent or an external JWT. |

Return generic errors at the edge. Record a sanitized reason and trace identifier
internally. Test that a protected endpoint cannot become public or service-only
through a missing header, failed dependency or alternate route.
