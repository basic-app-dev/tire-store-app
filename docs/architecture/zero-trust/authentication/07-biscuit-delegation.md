# Biscuit cache and delegation contract

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

## Parent credentials and request isolation

See [gateway integration](04-biscuit-issuance-and-gateway-integration.md) for the issuance sequence.

A parent is an ordinary appendable Biscuit. Its signed authority block identifies
the human by trusted issuer and subject, binds the session, and limits operations,
resources, recipients and expiration. The issuer computes the permitted grant.
Use a maintained library to derive children without the issuer's root key.
The parent is a sensitive bearer credential even when the root key is isolated.

Each gateway sidecar maintains a bounded in-memory cache. Key entries by a
SHA-256 fingerprint of the exact verified JWT plus the grant context, including
tenant or store boundary when applicable, permission profile, target set and
policy version. For example, the same employee JWT used for two different
store grants needs two entries. Derive grant context from trusted policy and
validated inputs. Never key solely on a caller-supplied store header. Never key by user ID alone. Coalesce concurrent misses for
the same key. Different replicas may independently obtain equivalent grants.

| Event | Behavior |
|---|---|
| Valid cache hit | Revalidate the external JWT and derive a new child from the unchanged parent. |
| Miss, eviction or expiration | Obtain a parent from the issuer and verify it before caching. |
| Refreshed JWT | Its new fingerprint selects a separate entry on the next request. |
| Known revocation or permission change | Invalidate affected entries across replicas and reject revoked grants. |
| Issuer outage | Continue only with valid, sufficiently fresh cached grants. Reject misses. |

Proposed starting values for measurement, not production settings:

- Parent expires at the earliest of external JWT expiry, issuance plus 60 seconds
  and the authorization freshness deadline. Cache eviction alone cannot enforce
  expiry on a downstream copy. Encode expiration as a mandatory check.
- Child expires at the earlier of parent expiry and derivation plus 15–30 seconds.
  A child derived at second 50 of a 60-second parent has at most 10 seconds left.
- Derive siblings independently. Two reads and one cancellation produce three
  separate children, each beginning with the parent and one request block.

Invalidating a parent cache entry does not revoke children already in circulation.
Define revocation propagation, maximum tolerated staleness and key rotation overlap
before rollout. Distribute trusted public keys independently and reject unknown
keys. Never log bearer tokens or delegation proofs.

## What changes at each hop

Authenticate each connection and authorize every request. Verify the complete
signature chain and proof, issuer trust, credential profile, intended recipient,
expiry and all checks using trusted local facts. Derive the action and resource
from the actual endpoint and validated inputs. Enforce ownership and current
business state separately. Never let an appended block assert trusted identity.

| Downstream need | Caller action |
|---|---|
| Same minimal authority and permitted recipient | Forward unchanged. |
| Less authority | Append one block batching all new restrictions before sending. |
| Multiple independent branches | Derive siblings from the incoming token, one per required grant. |
| Authority outside the grant | Reject or obtain separate authorization. Attenuation cannot add rights. |

For example, Automotive Operations may receive a checkout grant covering stock
lookup and reservation for four units of product 456 at store 10. For a stock
lookup, delegate only the lookup to Automotive Product. For reservation, derive
a separate child limited to the approved order, store, product and quantity.
A lookup-only child cannot be converted to a reservation grant.

All earlier checks still apply. Keep the original business purpose distinct from
the immediate endpoint action. A check requiring the current action to equal
`checkout` would also reject a later `inventory:read` action. Model approved
suboperations explicitly and test them against the whole chain.

## Compromise, replay and chain growth

A compromised recipient can retain and replay any credential it receives.
It cannot be trusted to attenuate voluntarily. Restrict before handing off and
require the receiver to enforce endpoint-specific constraints independently.
For mutations, bind a stable operation ID to the user, action and resource and
enforce idempotency atomically with the business change. A short TTL alone
does not prevent replay. Record correlation IDs and decisions separately.
Ordinary attenuation blocks do not prove which workload appended them.

With bounded block sizes, verifying b block signatures takes O(b) work.
Across 20 receivers seeing 1 through 20 blocks, that is 210 block signature
checks, excluding proof and policy evaluation. Twenty receivers seeing the
same two blocks perform 40. Measure encoded bytes and policy cost separately.

- Benchmark 1, 5, 10 and 20 blocks, including concurrent traffic, CPU, tail
  latency, proxy header limits and Datalog evaluation limits.
- Set block, byte and evaluation budgets from measurements. Five total blocks
  is a test candidate. A credential at the limit may still pass unchanged if
  it already grants only the required authority.
- If mandatory narrowing would exceed a budget, reject the delegation.
  Never drop signed blocks or forward broader authority to stay under a limit.
- Controlled reissuance remains an optional future design. It requires a trusted
  issuer and a restricted schema that preserves every effective constraint,
  expiry, revocation dependency and delegation limit. Resetting the block count
  must not reset authority. Arbitrary Datalog consolidation is unsupported.

## Verification before adoption

Test cross-session and cross-realm isolation, refresh, concurrent cache misses,
replica changes, stale policies, issuer outages and signing-key rotation.
Exercise unauthorized mesh callers, spoofed headers, mismatched resources,
tampered blocks, replayed writes and over-budget delegation. Confirm protected
routes fail closed and public reads still enforce the configured workload policy.

See [Biscuit Datalog](https://doc.biscuitsec.org/reference/datalog.html) and
[the Java library](https://doc.biscuitsec.org/usage/java).
