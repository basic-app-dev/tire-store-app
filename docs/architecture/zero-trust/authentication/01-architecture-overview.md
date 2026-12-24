# Architecture overview

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

CarZoneAuto separates human authentication, delegated authority and workload
identity. The gateway is the only public entry point for application APIs.
The [request sequence](README.md#protected-request) shows the complete path.

## Deployment topology

```mermaid
flowchart LR
    F[Frontend] -->|Login or refresh| K[Keycloak]
    F -->|HTTPS and external JWT| G
    subgraph Edge[APISIX Pod]
      G[APISIX] -->|Local request| S[Biscuit sidecar]
      S -->|Restricted child| G
      P[Linkerd proxy]
      S --> P
      G --> P
    end
    P -->|mTLS on cache miss| I[Dedicated Biscuit issuer]
    P -->|mTLS and child| A[Service A]
    A -->|mTLS and same or narrower child| B[Service B]
```

The issuer and services each have their own Linkerd proxy. The gateway's
Biscuit sidecar is a separate container that shares the gateway Pod's network
and workload identity. It has no root signing key. Backend services use a shared
Java library to verify and attenuate credentials locally.

## Choose the request path

| Request | Edge behavior | Receiving service |
|---|---|---|
| Public catalog read | Match the explicit method and path allowlist. Skip human issuance. | Accept only the permitted caller and public data projection. |
| Customer checkout | Validate the JWT, then obtain a request-specific child from the sidecar. | Verify delegated authority and enforce current order and inventory rules. |
| Scheduled reconciliation | No public entry point. | Accept only the scheduled workload on an explicitly service-only endpoint. |

## Example checkout

Automotive Operations coordinates the order. It receives a child bound to the
customer, store, order intent and permitted items. It can derive separate
credentials for Automotive Product to reserve inventory and Store Management
to reserve a bay, provided the grant permits both. Neither branch inherits
the other's additional restrictions. An order ID created during processing
can narrow the grant when backed by verified order state.

The receiving services check the actual item, quantity and store against their
own data. A successful authorization does not guarantee inventory availability.
Reservation and duplicate prevention remain transactional business decisions.

## Rollout

Start with one gateway replica and a separately deployed issuer. Validate a
public read, a protected write and a two-service delegation before scaling.
A second replica gets a separate in-memory cache. Measure duplicate issuance
before considering shared storage. The proposal covers synchronous requests.
Delayed jobs and events need an explicit authorization contract before they
can act for a user. Never enqueue a short-lived bearer credential as durable authority.
