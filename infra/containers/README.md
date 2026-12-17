# 🐳 Tire Store Platform — Container Architecture & Infrastructure

> **Primary Container Reference**: Multi-stage Dockerfile inventory, build contexts, security standards, and local container orchestration for the Automotive Platform.

---

## 1. Container Inventory & Port Allocation

| Component | Service Domain | Port | Dockerfile Location | Build Context | Image Name |
| :--- | :--- | :---: | :--- | :--- | :--- |
| **`automotive-operations`** | Orders, Saga orchestration | `8091` | `backend/services/automotive-operations/Dockerfile` | `backend/services/automotive-operations` | `tire-store/automotive-operations:latest` |
| **`automotive-product`** | Tires, parts, fitment | `8092` | `backend/services/automotive-product/Dockerfile` | `backend/services/automotive-product` | `tire-store/automotive-product:latest` |
| **`vehicle-sales`** | Used vehicle sales, deposits | `8093` | `backend/services/vehicle-sales/Dockerfile` | `backend/services/vehicle-sales` | `tire-store/vehicle-sales:latest` |
| **`vehicle-product`** | VIN-specific inventory | `8094` | `backend/services/vehicle-product/Dockerfile` | `backend/services/vehicle-product` | `tire-store/vehicle-product:latest` |
| **`notification`** | SMS, Email, Push dispatch | `8095` | `backend/services/notification/Dockerfile` | `backend/services/notification` | `tire-store/notification:latest` |
| **`identity-access`** | Users, roles, Keycloak OIDC | `8096` | `backend/services/identity-access/Dockerfile` | `backend/services/identity-access` | `tire-store/identity-access:latest` |
| **`store-management`** | Branches, service bays, appointments | `8098` | `backend/services/store-management/Dockerfile` | `backend/services/store-management` | `tire-store/store-management:latest` |
| **`customer-web`** | Next.js 14 Customer Web storefront | `3000` | `apps/customer-web/Dockerfile` | `.` *(Monorepo Root)* | `tire-store/customer-web:local` |
| **`employee-web`** | Next.js 14 Employee/Manager Portal | `3001` | `apps/employee-web/Dockerfile` | `.` *(Monorepo Root)* | `tire-store/employee-web:local` |
| **`customer-mobile-dev`** | Expo Metro Dev Server (profile `mobile-dev`) | `8081` | — *(dev-only `node:20-alpine`)* | `.` *(Monorepo Root)* | — |
| **`employee-mobile-dev`** | Expo Metro Dev Server (profile `mobile-dev`) | `8082` | — *(dev-only `node:20-alpine`)* | `.` *(Monorepo Root)* | — |

---

## 2. Multi-Stage Build Architecture

### A. Spring Boot Microservices
- **Builder Stage**: `eclipse-temurin:25-jdk`
  - Uses the service's own standalone Gradle Wrapper (`./gradlew`).
  - Layer caching: copies `gradle/`, `gradlew`, `settings.gradle.kts`, `build.gradle.kts` before application source.
  - Compiles classes, executes JUnit 5 test suite, and packages the executable Spring Boot JAR (`./gradlew bootJar --no-daemon`).
- **Runtime Stage**: `eclipse-temurin:25-jre`
  - Minimal JRE container image (size ~540MB, 144MB compressed).
  - Copies solely the packaged JAR (`/app/app.jar`).
  - Configures container-aware JVM memory cgroups (`-XX:MaxRAMPercentage=75.0 -XX:+UseContainerSupport`).
  - Uses `exec` signal forwarding to guarantee sub-second graceful `SIGTERM` shutdowns.

### B. Next.js Web Application
- **Builder Stage**: `node:20-alpine` + `pnpm@9.15.0`
  - **Build Context**: Monorepo root (`.`), necessitated by internal workspace package dependencies (`@tire-store/ui`, `@tire-store/api-client`, `@tire-store/tailwind-config`, `@tire-store/typescript-config`, `@tire-store/eslint-config`).
  - Frozen lockfile validation (`pnpm install --frozen-lockfile`).
  - Next.js standalone server compilation (`output: 'standalone'`).
- **Runtime Stage**: `node:20-alpine`
  - Lightweight runner image (size 222MB, 53MB compressed).
  - Copies only `.next/standalone`, public static assets, and `.next/static`.

---

## 3. Security Standards

1. **Non-Root Execution**:
   - Spring Boot services execute under unprivileged system user `appuser:appgroup` (`UID:GID 1001`).
   - Web frontend executes under unprivileged system user `nextjs:nodejs` (`UID:GID 1001`).
2. **Zero Embedded Secrets**:
   - Images contain no credentials, private keys, or environment secrets. Configuration is injected at runtime via environment variables or Kubernetes ConfigMaps/Secrets.
3. **No Host Filesystem Dependencies**:
   - Containers are completely self-contained and run without requiring host source code mounts.

---

## 4. Developer Container Tooling (`scripts/docker/`)

| Script | Purpose | Example Usage |
| :--- | :--- | :--- |
| **`build.sh`** | Builds a single container image | `./scripts/docker/build.sh automotive-product` |
| **`build-all.sh`** | Builds all 9 platform container images | `./scripts/docker/build-all.sh` |
| **`run.sh`** | Runs a single container (foreground or background) | `./scripts/docker/run.sh web --background` |
| **`run-all.sh`** | Starts all 9 containers in background | `./scripts/docker/run-all.sh` |
| **`health.sh`** | Probes container health status | `./scripts/docker/health.sh all` |
| **`logs.sh`** | Inspects live logs from a running container | `./scripts/docker/logs.sh store-management -f` |
| **`stop.sh`** | Stops and removes owned containers | `./scripts/docker/stop.sh all` |
| **`clean.sh`** | Cleans owned containers and images | `./scripts/docker/clean.sh --images` |

---

## 5. Local Docker Compose Integration

A convenience Docker Compose manifest is provided at `infra/containers/docker-compose.yml` to spin up the entire application layer on a dedicated bridge network:

```bash
# Start all 9 services in background
docker compose -f infra/containers/docker-compose.yml up -d

# Check health and service status
docker compose -f infra/containers/docker-compose.yml ps

# View aggregate logs
docker compose -f infra/containers/docker-compose.yml logs -f

# Gracefully stop all services
docker compose -f infra/containers/docker-compose.yml down
```

### Keycloak employee administration client

`identity-access-admin` is a confidential OIDC client for `client_credentials` in
`carzoneauto-internal`. It is separate from `identity-access-service`. Its
configuration disables interactive grants and full scope and omits the
`carzoneauto-end-user` scope. The service account has no administrative role or
policy grants while TIRE-241's permission contract is pending. TIRE-211's hold on
destructive compensation remains in effect.

**Fresh realm.** Compose starts Keycloak with `--import-realm`. The
[internal realm definition](keycloak/carzoneauto-internal-realm.json) creates the
client and adds the optional, single-valued `provisioning_correlation_id` user
attribute with admin-only read and write access. The rest of the profile matches
the [Keycloak 26.8.2 defaults](https://github.com/keycloak/keycloak/blob/26.8.2/services/src/main/resources/org/keycloak/userprofile/config/keycloak-default-user-profile.json).
Keycloak generates the client secret at creation. An authorized operator stores
it in the environment's secret store for Identity Access. Keep the value out of
realm files, environment examples, shell history, logs, and Git.

**Existing realm.** Startup import skips an existing realm. In an approved
environment, use the Admin Console or Admin REST API for a targeted update to
`carzoneauto-internal`.

1. Look up the exact client ID and inspect the current User Profile. If either
   the client or the correlation attribute already exists with conflicting
   settings, stop for operator review before making changes.
2. If the client is absent, create it from the `identity-access-admin` client
   object in the realm definition. For an existing match, verify its grant
   settings, linked scopes, and effective service-account permissions. Reuse
   its credential. Rotate credentials only as a separate, coordinated action.
3. If the correlation attribute is absent, append its definition to the realm's
   current User Profile. Preserve all other attributes, groups, validations, and
   the unmanaged-attribute policy when applying the merged profile.
4. Read back the client and profile. A second application should verify both
   entries and finish without changes. Keep the existing realm and data volume
   in place throughout the update.
