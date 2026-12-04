# Identity Access database foundation (TIRE-156–160)

## Scope and approved Jira deviation

This implementation follows `TIRE(146-150)-Peter` for identity-access. The owner explicitly approved keeping `flyway_metadata.flyway_schema_history`, rather than the single-schema Flyway configuration in TIRE-156/TIRE-159. Jira is unchanged. Both schemas are local to `identity_access_db`, not shared across service databases.

- Application schema: `identity_access`
- Migration metadata schema: `flyway_metadata`
- Migration role: `identity_access_migrator`
- Runtime role: `identity_access_app`

The migrator can create/modify objects in both schemas. Runtime has business-table CRUD and sequence permissions but no schema CREATE, table DDL, or metadata access. Separate metadata avoids accidentally granting history DML through application default privileges and blanket grants. Administrators remain privileged. Local processes receive both credential sets; production processes must receive runtime credentials only.

## Provisioning and configuration

Reuse `infra/postgre-provisioner/databases/identity-access.yml` with the existing reviewed Ansible workflow. It uses `template0`, requests no extensions, and creates no domain tables. Reprovisioning preserves data while reapplying role/grant configuration. Never run provisioning/reset against a shared or production environment without target verification and explicit approval. Foreign/Keycloak databases must also restrict PUBLIC CONNECT; role names alone do not guarantee isolation.

Copy `.env.example` to ignored local `.env` and supply credentials securely. Spring Boot does not automatically load a shell .env file; explicitly export variables or use the existing environment loader. No credentials should be committed.

- Host URL example: `jdbc:postgresql://127.0.0.1:5433/identity_access_db` (adjust to actual configured port).
- Docker Compose reads the service .env and overrides URL with `jdbc:postgresql://postgres:5432/identity_access_db`.
- Runtime search path: `identity_access, pg_catalog`; PUBLIC and metadata excluded.
- Hibernate validates only; open-in-view disabled. Pool sizes are provisional development values.
- Service port 8096 and Actuator settings are preserved.
- Local startup Flyway uses separate migration credentials. The prod profile disables Flyway; production requires no migration credentials. A production migration job is outside scope.

No domain entities, legacy migrations/seeds, Keycloak integration, or production deployment are added.

## Future migrations

`src/main/resources/db/migration/` intentionally contains only `.gitkeep`. Use `V<version>__<description>.sql` for approved future migrations. Do not restore legacy profile migrations or seeds.

**Schema-qualify business objects as `identity_access.<object>`**: Flyway's default schema is metadata, and Hibernate's default schema does not control Flyway SQL. Validation is enabled, clean disabled, baseline/out-of-order execution disabled. Changing history location on an initialized database requires an explicit migration and recovery plan, not just a config edit.

## Tests

Use Java 25, the checked-in Gradle 9.9.2 wrapper, Docker, and the existing provisioner Python environment/Ansible collection. From the repository root:

```sh
export PATH="$PWD/infra/postgre-provisioner/.venv/bin:$PATH"
(cd backend/services/identity-access && ./gradlew test bootJar --no-daemon)
(cd infra/postgre-provisioner/db-integration-test && ./gradlew test -Pservice=identity-access --no-daemon)
```

The existing central contract tests run actual provisioning, role authentication, CRUD/DDL permissions, foreign database/schema denial, repeated provisioning, and history protection after initial/subsequent/no-op migrations. Identity-specific tests deliberately contaminate template1 with postgis/btree_gist in a disposable PostGIS-image container, verify neither leaks into the identity database, verify no domain tables are provisioned, and reject connections to an isolated synthetic Keycloak database. They do not access a real Keycloak database.

Service tests keep contextLoads enabled and verify JdbcClient, runtime search path, Hibernate validation, prod startup without migration credentials, and startup failure on invalid test-only SQL (PostgreSQL syntax SQLSTATE 42601). Test entities are outside the application's package scan. Fixtures remain outside production resources and the production JAR.

`test-enabled-services.yml` adds identity-access to selective CI. Automotive-product retains its original 30 contract tests; the three new identity-only cases are explicitly skipped for automotive-product.

## Local verification results

- Identity-access: 6 service tests, zero failures/errors/skips.
- Identity-access: 33 database contract tests, zero failures/errors/skips.
- Automotive-product regression: 30 executed passing tests; 3 new identity-only cases skipped.
- Standalone service copy: dependencies, compileJava, and bootJar succeeded.
- Production JAR inspection: no test fixtures or legacy migrations.

All database writes were confined to disposable Testcontainers. No shared development/production database was provisioned. No commit, push, Jira update, or deployment is implied by these local results.
