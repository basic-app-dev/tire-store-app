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

`identity-access-admin` is a confidential OpenID Connect client in
`carzoneauto-internal` for the `client_credentials` grant. It has its own
credential, separate from `identity-access-service` and the human OIDC clients.
Authorization code, implicit and direct access grants are disabled, as are
Device Authorization, CIBA, standard token exchange, JWT authorization grants,
client-credentials refresh tokens, Authorization Services and Full Scope
Allowed. Redirect URIs and web origins are empty.

Keycloak 26.8.2 requires an Admin REST API bearer token to carry
`kc-admin-api` in its scope and the realm Admin API base URL in its audience.
The built-in audience mapper derives that URL from the configured frontend URL.
Confirm that URL in each target environment before Admin API use and keep
audience enforcement enabled. The scope supplies token claims only.
[Keycloak 26.8.2 upgrade guide](https://www.keycloak.org/docs/26.8.2/upgrading/#admin-rest-api-now-enforces-an-audience-check)

**Fresh realm.** Compose uses `--import-realm`. The
[internal realm definition](keycloak/carzoneauto-internal-realm.json) declares
the built-in `kc-admin-api` scope and mapper so the import can link it as a
default scope on `identity-access-admin` without making it a realm default.
The profile adds the optional, single-valued `provisioning_correlation_id`
attribute with admin-only read and write access. The existing profile defaults
are preserved and no token mapper exposes this attribute. Uniqueness and trusted
ownership of a correlation ID require application-level enforcement.

An authorized environment operator stores the Keycloak-generated client secret
in that environment's secret store for Identity Access. Keep it out of realm
files, environment examples, shell history, logs and Git.

**Existing realm.** Startup import skips an existing realm. In an approved
environment, reconcile through the Admin Console with targeted changes to
`carzoneauto-internal`.

1. Look up the exact client ID, the realm's built-in `kc-admin-api` scope and
   the current User Profile. Stop for operator review if an existing
   configuration conflicts with the realm definition.
2. If the scope is absent, confirm the Keycloak version and restore it from the
   realm definition. Create the client if absent and verify its grant settings.
   Link `kc-admin-api` to this client as Default, keeping it off the realm
   defaults. Verify that the service account has no administrative role or
   policy grants. Reuse an existing matching credential and coordinate any
   rotation separately.
3. Append the correlation attribute if absent. Preserve all existing
   attributes, groups, validations and the unmanaged-attribute policy.
4. Read back the client, scope assignment and profile. A second reconciliation
   should require no changes. Keep the realm and its data volume in place.

**Administrative permission approval.** Before activating administrative
permissions, the architecture owner must approve enforcement for employee
creation, correlation lookup, required-action email and verification,
enable/disable, and session revocation. Keep `realm-admin` and broad
user-management grants out of this client. TIRE-211 holds destructive
compensation until a coordination contract prevents a delayed delete from
racing with successful provisioning.

TIRE-240 owns the separate internal service-account clients and audiences.
TIRE-244 still requires those clients, approved administrative permissions and
live verification of token claims, audience isolation and operation-level
access. This configuration provides the client and profile prerequisites.
