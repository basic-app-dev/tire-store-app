# Customer Web (`@tire-store/customer-web`)

Customer-facing Next.js 14 App Router storefront migrated from legacy `apps/web`.

- **Default Port**: `3000`
- **Dev**: `pnpm dev:customer-web` (or `pnpm --filter @tire-store/customer-web dev`)
- **Build**: `pnpm --filter @tire-store/customer-web build`
- **Docker**: `tire-store/customer-web:local` (`apps/customer-web/Dockerfile`)
- **Kubernetes**: `infra/kubernetes/base/frontend/customer-web/`
