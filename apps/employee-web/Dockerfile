# Multi-stage Dockerfile for Next.js employee web application (@tire-store/employee-web)
# Build Context: Repository root (required for pnpm workspace packages)

FROM node:20-alpine AS base
ENV PNPM_HOME="/pnpm"
ENV PATH="$PNPM_HOME:$PATH"
RUN corepack enable && corepack prepare pnpm@9.15.0 --activate

# Stage 1: Install dependencies based on pnpm lockfile
FROM base AS deps
WORKDIR /app

COPY pnpm-lock.yaml pnpm-workspace.yaml package.json turbo.json ./
COPY apps/customer-web/package.json apps/customer-web/
COPY apps/employee-web/package.json apps/employee-web/
COPY apps/customer-mobile/package.json apps/customer-mobile/
COPY apps/employee-mobile/package.json apps/employee-mobile/
COPY packages/api-client/package.json packages/api-client/
COPY packages/ui/package.json packages/ui/
COPY packages/tailwind-config/package.json packages/tailwind-config/
COPY packages/typescript-config/package.json packages/typescript-config/
COPY packages/eslint-config/package.json packages/eslint-config/

RUN pnpm install --frozen-lockfile

# Stage 2: Build the Next.js production bundle
FROM base AS builder
WORKDIR /app

COPY --from=deps /app/node_modules ./node_modules
COPY --from=deps /app/apps/employee-web/node_modules ./apps/employee-web/node_modules
COPY pnpm-lock.yaml pnpm-workspace.yaml package.json turbo.json ./
COPY packages/ ./packages/
COPY apps/employee-web/ ./apps/employee-web/

ENV NEXT_TELEMETRY_DISABLED=1
ENV NODE_ENV=production

RUN pnpm --filter @tire-store/employee-web build

# Stage 3: Minimal production runner
FROM node:20-alpine AS runner
WORKDIR /app

ENV NODE_ENV=production
ENV NEXT_TELEMETRY_DISABLED=1
ENV PORT=3001
ENV HOSTNAME="0.0.0.0"

RUN addgroup --system --gid 1001 nodejs && \
    adduser --system --uid 1001 nextjs

COPY --from=builder /app/apps/employee-web/public ./apps/employee-web/public
COPY --from=builder --chown=nextjs:nodejs /app/apps/employee-web/.next/standalone ./
COPY --from=builder --chown=nextjs:nodejs /app/apps/employee-web/.next/static ./apps/employee-web/.next/static

USER nextjs

EXPOSE 3001

HEALTHCHECK --interval=10s --timeout=5s --retries=3 --start-period=10s \
  CMD wget -qO- http://localhost:3001/ >/dev/null || exit 1

CMD ["node", "apps/employee-web/server.js"]
