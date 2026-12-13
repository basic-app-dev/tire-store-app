# ADR 002 — Employee lifecycle audit integrity

- **Status** Approved (user-reported)
- **Decision authority** Project leader, as reported by the user at Checkpoint B. Approver identity, approval date, and a separate approval artifact were unspecified.
- **Scope** TIRE-184, TIRE-185, and H-01

## Context

The [Identity Access data definition](../architecture/service-blueprints/data-definitions/services/identity-access.md) calls lifecycle audit history immutable. The original V4 actor FK cleared attribution on employee deletion. The [provisioner](../../infra/postgre-provisioner/tasks/provision/permission.yml) granted runtime CRUD on application tables during creation and again during reconciliation. P11-DEC-08 through P11-DEC-10 define employee lifecycle, bootstrap, and audited deactivation and reactivation. P1-DEC-07 and P1-DEC-08 separate runtime, migration, and service database access.

## Decision

V6 replaces the audit actor FK action with `ON DELETE RESTRICT` and grants `identity_access_app` only table-level `SELECT` and `INSERT` on the audit table. An optional `database.append_only_audit_table` identifies one application table in an extension-free database. Provisioning applies its audit grants in the existing-object privilege transaction when the table exists. The migrator continues to own the audit table, and the runtime role keeps normal lifecycle sync task permissions. Ship V4, V5, and V6 in one integration PR and preserve the V1–V5 migration files. V6 requires the V5 bootstrap state table.

Alternatives considered were a one-time revoke, which repeat provisioning would undo, and an audit trigger, which would leave broader runtime grants and could block the FK's original nulling action implicitly. Explicit ACL and FK changes make the permission and deletion policies visible in the relevant contracts.

## Consequences and verification

Existing events retain their content and nullable actors. Employees referenced as actors remain in the database while those references exist. The provisioning-attempt retention window applies to provisioning attempts. Any future lifecycle audit purge or anonymization requires an approved retention policy. Authorized writers remain responsible for the facts they append. The migration owner and infrastructure administrators retain privileged control.

Adding the FK can lock the audit and employee tables and validate existing references. Use the provisioner revision carrying the exception for subsequent reconciliation. Verify clean and incremental migration, preserved rows and checksums, effective runtime grants, and repeated provisioning on disposable databases. If V6 fails before commit, resolve the error and retry the migration. If a later rollout fails, keep the migrated data and recover with compatible application code or a forward migration.
