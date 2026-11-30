# Employee Web (`@tire-store/employee-web`)

Employee, manager, and administrator Next.js 14 App Router operations portal.
All role and store-scoped permissions are enforced by the 7-microservice backend via Apache APISIX and Keycloak OIDC.

- **Default Port**: `3001`
- **Dev**: `pnpm dev:employee-web` (or `pnpm --filter @tire-store/employee-web dev`)
- **Build**: `pnpm --filter @tire-store/employee-web build`
- **Docker**: `tire-store/employee-web:local` (`apps/employee-web/Dockerfile`)
- **Kubernetes**: `infra/kubernetes/base/frontend/employee-web/`
