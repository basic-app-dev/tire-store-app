# Linkerd mTLS and service communication

[ZTA overview](README.md) · Version 0.3 · Provisionally approved for evaluation

Linkerd authenticates each immediate workload connection. Its control plane
manages workload certificates and distributes policy. Data-plane proxies
enforce policy on traffic. The control plane is not a synchronous authorization
endpoint for each business request.

## Connection policy

| Connection | Required protection |
|---|---|
| Frontend to APISIX | HTTPS and an external JWT on protected routes. |
| APISIX to local Biscuit sidecar | Loopback or protected Unix socket within the same Pod. |
| Sidecar to issuer | Linkerd mTLS, allowlisted gateway workload and verified source JWT. |
| APISIX to backend | Linkerd mTLS even for public reads. Require a child Biscuit on protected routes. |
| Backend to backend for a user | Linkerd mTLS, explicit caller permission and an eligible Biscuit. |
| Autonomous workload to backend | Linkerd mTLS and explicit permission for the service-only action. |

## Kubernetes deployment

1. Install compatible Gateway API resources and Linkerd charts through Helm.
   Coordinate shared CRD ownership with APISIX. Manage the trust anchor and
   issuer credentials separately from workload manifests.
2. Give the gateway, issuer and each backend a dedicated ServiceAccount.
   Restrict who can deploy Pods under those accounts. The gateway and its
   local sidecar share one identity.
3. Use Kustomize to enable proxy injection on selected Pod templates and roll
   out new Pods. Confirm the gateway's upstream connections traverse the mesh.
4. Set default-deny inbound policy. Use Linkerd Server, HTTPRoute,
   MeshTLSAuthentication and AuthorizationPolicy resources as appropriate to
   allow only named callers on the intended ports and routes. Verify actual
   HTTP visibility before relying on path or method policy.
5. Plan trust-anchor and issuer rotation with overlap. Monitor proxy readiness,
   renewal failures and remaining certificate validity. Do not permit plaintext
   fallback when credentials expire.

## Example policy and tests

Allow Automotive Operations to invoke a reservation operation on Automotive
Product. Deny Notification that same operation even with a copied Biscuit.
The receiving application must still check order, product, store and quantity.
Where the application needs peer identity, require a trusted handoff from the
proxy. Do not trust client-supplied identity headers.

Test the authorized path, an unrelated meshed caller, an unmeshed Pod, direct
Pod access and a route outside the allowlist. Verify probes and operational
ports have narrowly scoped exceptions. Check certificate renewal and failed
renewal behavior. Confirm ingress traffic can reach the public listener without
opening backend or issuer ports.

See [automatic mTLS](https://linkerd.io/docs/features/automatic-mtls/) and
[Linkerd authorization policy](https://linkerd.io/docs/features/server-policy/).
