# Engineering Standards and Repository Design

## Monorepo target (not an instruction to move existing files)
```text
automotive-platform/
├── backend/
│   ├── services/
│   │   ├── automotive-operations/     # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   │   ├── automotive-product/        # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   │   ├── vehicle-sales/             # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   │   ├── vehicle-product/           # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   │   ├── notification/              # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   │   ├── identity-access/           # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   │   ├── appointment/               # Legacy directory (target retired; merged into store-management per P5-DEC-01 — do not delete until Phase 3 migration)
│   │   └── store-management/          # Standalone Gradle project (settings.gradle.kts, build.gradle.kts, gradlew)
│   ├── libraries/{security-support,observability-support,api-error-support,test-support}/
│   └── contracts/{openapi,events}/
├── apps/{web,mobile}/
├── packages/{api-client,shared-types,design-tokens}/
├── deploy/{helm,argocd}/
├── infrastructure/{docker,compose,terraform}/
├── docs/{architecture,adr,api}/
├── .github/workflows/
└── pnpm-workspace.yaml
```

The gateway may live at `backend/gateway/`. The seven target backend services (`P5-DEC-01`; `appointment` merged into `store-management`) are standalone Gradle projects (each with its own `settings.gradle.kts`, `build.gradle.kts`, and Gradle Wrapper) inside the Git monorepo; there is no centralized root Gradle project. A separate pnpm workspace manages `apps/{web,mobile}` and `packages/*`. Each service requires its own `@SpringBootApplication`, JAR, container image, Kubernetes Deployment, and Flyway database migration set.

## Within each Spring service
Prefer package-by-feature, with `api/`, `application/`, `domain/`, `infrastructure/` under each business feature. Use explicit application use cases and domain invariants. Controller DTOs are not JPA entities; external adapters should not leak into the domain. Avoid gratuitous separate Gradle subprojects for every package.

## APIs and integration
- OpenAPI contract per service; generated TypeScript client for web/mobile; standard validation, pagination, errors (Problem Details where appropriate), dates/timezones, IDs and versioning.
- Versioned event schema with event ID, source, type, schema version, timestamp, correlation ID and payload.
- REST calls: deadline/timeout, authorization, bounded/safe retries, error translation and traces.
- RabbitMQ: durable topic exchange `tirestore.events`, transactional outbox (`<schema>.outbox_event`) with publisher confirms and `mandatory` routing, idempotent consumers (`<schema>.consumer_inbox` keyed by `(consumer_name, event_id)`), manual ACK only after local SQL commit, 5 total broker delivery attempts before quarantine DLQ; never assume exactly-once delivery.
- Cross-service workflows: documented orchestration, timeout policy, hold expiry and compensations. No distributed SQL transactions by default.

## Security
- Open-source Keycloak realm `carzoneauto` (end-user API audience `carzoneauto-api`, `account_type` claim `CUSTOMER` | `EMPLOYEE`; omitted on service tokens). Access tokens `5m`, refresh rotation enabled (`revokeRefreshToken=true`, `refreshTokenMaxReuse=0`; token-family revocation must be verified on pinned Keycloak version; clients fail safely and require reauth on refresh failure), offline tokens disabled; customer SSO idle `7d` / max `30d` (MFA optional); employee idle `30m` / max `12h` (MFA required via conditional OTP on `account_type = EMPLOYEE`; employee portals enforce `30m`/`12h` server/BFF limits, send `prompt=login` + `max_age=0` on expiry/reauth, and verify `auth_time`, preventing silent SSO bypass).
- Web (`customer-web`, `employee-web`) uses confidential BFF OIDC code flow with opaque `session_id` in HTTP-only `Secure` `SameSite=Lax` cookies, CSRF protection, and a **dedicated frontend session Redis** (strictly separated from `automotive-operations` Redis, with independent ACL-enforced credentials, namespaces, cookie names, and distributed single-flight refresh coordination per `P11-DEC-22`; failing closed when Redis or refresh outcome is uncertain); mobile (`customer-mobile`, `employee-mobile`) uses public OIDC code flow with PKCE `S256`, system browser, and `expo-secure-store` (zero Redis dependency).
- Service-to-service calls use Keycloak Client Credentials Flow (`{service}-service` confidential clients, independent secret-managed credentials, zero shared secrets, separate from `identity-access-admin`, recipient-specific internal audiences `{recipient}-internal` — never `carzoneauto-api` alone — and strict token-type separation; no mTLS/service mesh in this phase).
- APISIX strips spoofable headers (`X-User-Id`, `X-Customer-Id`, `X-Employee-Id`, `X-Store-ID`, `X-Account-Type`) and blocks external access to `/internal/**` and `/api/v1/identity/validate-access` (`SEC-04`). Every downstream service independently validates JWTs (`iss`, `aud`, signature, `exp`) and resolves `(iss, sub)` + `account_status = 'ACTIVE'` / `customers.is_active = TRUE` via `ACT-IDN-004` (passing `end_user_assertion` without logging raw tokens; failing closed on `401`/`403`/`503`).
- Do not trust client-provided `store_id` alone. Derive/validate authorized store access server-side.
- Role-management and employee lifecycle mutations (`P11-DEC-16`–`P11-DEC-18`) enforce `shop_worker`-only authority for `store_manager`, `ACTIVE`-only eligibility for new `super_admin` grants, canonical caller-target `'emp-authz:{id}'` advisory locking (never holding DB locks across external REST calls), and immediate denial of subsequent `ACT-IDN-004` checks upon revocation without claiming cross-service atomic transactions for already-authorized in-flight requests.
- Customer mandatory preferred-store onboarding (`P11-DEC-19`–`P11-DEC-21`) is enforced by backend `ACT-IDN-004` allowlist guards (`409 PREFERRED_STORE_REQUIRED` / `PREFERRED_STORE_INACTIVE` / `STORE_SWITCH_INPROGRESS`) and dedicated onboarding routes in `customer-web` and `customer-mobile` (PostgreSQL `customers.preferred_store_id` is authoritative; never `localStorage`, mobile storage, or session flags).
- TLS, least-privilege DB accounts, secrets out of source control, secure audit logs and no raw payment-card storage.

## Persistence
Each service owns **one logical PostgreSQL database and one matching named schema**, with explicit Flyway `schemas`/`defaultSchema` configuration and qualified DDL. Separate migration roles (DDL on own schema only) from least-privilege runtime roles (DML only, zero cross-service grants). Use Spring Data JPA for ordinary entity persistence/CRUD together with `JdbcClient` (or explicit SQL) for deterministic locking, conditional updates, and PostgreSQL-specific queries, preserving local Spring-managed transactions and persistence-context synchronization (`P1-DEC-06`). Flyway executes at startup in local development (with separate migration credentials) and via a pre-rollout migration job in production where application processes receive runtime credentials only (`P1-DEC-08`); Flyway remains restricted to application-owned schema migrations, and required extensions are installed by administrative database provisioning without granting superuser privileges to migration or runtime roles (`P1-DEC-10`); do not enable automatic Hibernate schema mutation (`ddl-auto=validate`). Use constraints and locking/atomic operations for inventory and exclusive resource holds. Do not use Redis as a source of truth.

## Observability, testing and quality
Actuator probes; consistent structured logs and trace propagation across HTTP/messages; Micrometer and OpenTelemetry. Unit, controller, PostgreSQL/RabbitMQ Testcontainers integration, authorization, contract and cross-service workflow tests. Include concurrent booking/stock scenarios, idempotency and partial failures. Enforce dependency direction/package access via ArchUnit. Do not claim a test passed unless executed and observed.

## Collaboration and safety
Separate **APPROVED**, **REPOSITORY-OBSERVED**, **ASSUMPTION**, **RECOMMENDATION**, **PENDING-APPROVAL** in agent reports. Preserve existing code and data until migration is explicitly approved. No unsolicited delete/overwrite, secrets disclosure, commit, push, merge, deploy or external resource changes. Prefer cohesive incremental changes and reusable contracts rather than duplicated disconnected code.
