# Shared Spring Boot security framework

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

Provide a shared Java library for protected business services. Each service
runs its own verifier and owns its business decisions. The shared library
does not hold the issuer signing key or require a gateway sidecar in each backend.

## Inbound processing

1. Assign an explicit endpoint mode (public projection, human delegated or
   service-only). Deny undeclared modes. The mesh enforces the peer policy
   before application processing.
2. For delegated access, require exactly one supported internal credential.
   Enforce encoded size and parsing limits before expensive work. Select a
   trusted root key from configured verification material and reject unknown
   keys. Verify all signatures, the final proof and all inherited checks.
3. Supply trusted facts for current time, local recipient, original purpose,
   actual operation and canonical resources. Validate the purpose against
   issuer authority. Enforce evaluation time, rule and fact limits. Deny on
   unsupported vocabulary, conflicting facts, timeout or missing data.
4. Build a request-local Spring Security principal from verified identity
   facts. Keep the immediate peer separate from the human. Clear context
   after completion and isolate concurrent and asynchronous requests.
5. Apply ownership, current permissions and domain invariants before executing
   the operation. For writes, atomically enforce idempotency and reject reuse
   of the same operation ID with different inputs.

## Outbound clients

Register allowed destinations and operations explicitly. Determine the minimum
grant for each call. Forward unchanged only when already minimal and valid
for that recipient. Otherwise derive a separate restricted sibling for each
branch. Reject expansion, unsupported attenuation and exhausted budgets.
Do not attach credentials to arbitrary URLs or follow cross-origin redirects
with credentials. Service-only clients never silently inherit a user grant.

## Observability and acceptance tests

Instrument supported HTTP clients and servers with OpenTelemetry. Propagate
trace context independently of credentials. Export spans asynchronously to
a collector and use Jaeger to inspect a request across gateway, issuer and
services. These are proposed tools. Diagnostic context is never proof of delegation.

Measure cache hits, issuer calls, encoded bytes, block counts, verification
latency, authorization time and denials. Avoid raw credentials, request bodies,
personal identifiers and resource IDs in telemetry labels. Scrub authorization
headers in traces and error reports.

Before adoption, test a real issuer-to-Java verification round trip, sibling
isolation, expired and tampered credentials, wrong recipients, conflicting
request facts, simultaneous users, duplicate writes and downstream timeouts.
Trace both a cache hit and miss. Confirm a rejected request has no business
side effects and a telemetry outage cannot bypass or block authorization.

See the [Java Biscuit library](https://doc.biscuitsec.org/usage/java) and
[delegation performance plan](07-biscuit-delegation.md).
