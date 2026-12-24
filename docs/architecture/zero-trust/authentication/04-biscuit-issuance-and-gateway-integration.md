# Biscuit issuance and gateway integration

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

The dedicated issuer creates authority. The gateway sidecar can narrow that
authority locally. Only the issuer has access to the root signing key. Keycloak
continues to authenticate humans and refresh their lightweight access tokens.

## Protected request pipeline

1. APISIX resolves the canonical route, rejects forbidden paths and strips
   spoofable headers. Validate the external credential on every protected
   request, including requests that will hit the parent cache.
2. Pass the source credential and canonical method, route, resource identifiers
   and relevant validated inputs to the Pod-local sidecar. Map routes to an
   approved operation vocabulary. Reject ambiguous inputs and unmapped routes.
3. Look up the parent using the [cache contract](07-biscuit-delegation.md).
   On a usable hit, proceed to derivation. On a miss, coalesce concurrent
   requests for the same grant and call the internal issuer over mTLS.
4. The issuer authenticates the gateway workload and independently validates
   the external token. Resolve the grant from authoritative user, session and
   authorization data. Reject unsupported audiences and requests beyond that
   grant. The source JWT is transient input and must never enter logs or caches.
5. The issuer returns an appendable, signed parent. The sidecar validates its
   signature, source binding, expiry and grant context before caching it.
6. Derive a fresh child from the original parent. Batch the operation, resource,
   request binding and shorter expiry into one restriction block. Return only
   the child to APISIX. Reject failures and empty or malformed success responses.
7. Replace the external bearer credential with the internal credential before
   routing. Do not forward duplicate credentials, expose the child in responses
   or allow request headers to override the sidecar result.

## Replica and failure behavior

A request routed to a second replica may obtain another parent for the same
source token. Cache coherence is not a prerequisite for normal issuance.
Authorization changes still require bounded freshness and revocation handling
across replicas. A refreshed external JWT selects a different entry.

A sidecar failure prevents protected forwarding. An issuer outage permits
only still-valid, sufficiently fresh cache hits. Bound timeouts and retries.
Do not use expired grants while waiting for a dependency to recover.

## Integration decisions to verify

Evaluate APISIX [forward-auth](https://apisix.apache.org/docs/apisix/plugins/forward-auth/)
before writing a custom plugin. Verify execution order with edge authentication,
how rewritten paths map to the actual backend operation, access to validated
body fields, and replacement of Authorization on success. If the integration
cannot safely bind a field, enforce the restriction at an authorized service
that has the required data or reject the workflow.

Define the internal header format, issuer API, grant schema and key distribution
before implementation. No public route may reach the issuer. A business service
cannot request a fresh parent to bypass restrictions. Controlled reissuance
remains outside the normal path.
