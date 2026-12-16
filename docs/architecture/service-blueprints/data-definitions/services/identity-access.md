# Physical Data Architecture Specification: `identity-access`

> **Service Identity**: `identity-access` (Port 8096)
> **Status**: AUTHORITATIVE IMPLEMENTATION SPECIFICATION (`P11-DEC-01`–`P11-DEC-10`; resolves `SEC-02`, addresses `SEC-05`; DDL **NOT EXECUTED**)
> **Primary Storage**: PostgreSQL (separated `customers` & `employees` profiles with `(identity_issuer, identity_subject)` OIDC mapping, durable `preferred_store_switch_attempts`, durable `employee_provisioning_attempts`, `employee_lifecycle_sync_tasks`, `employee_lifecycle_audit_log`, store-scoped & global role assignments, customer garage vehicles, outbox/inbox)
> **Logical Database**: `identity_access_db` | **Database Schema**: `identity_access`
> **Flyway & Role Ownership (`OPS-01`, `P1-DEC-01`, `P1-DEC-08`)**: `spring.flyway.schemas=identity_access`, `spring.flyway.default-schema=identity_access`; migration role `identity_access_migrator` (DDL on `identity_access` only), runtime role `identity_access_app` (DML only, zero cross-DB/schema grants).

---

## 1. Entity-Relationship Model (`P11-DEC-01`–`P11-DEC-10`)

```mermaid
erDiagram
    CUSTOMER ||--o{ CUSTOMER_GARAGE_VEHICLE : owns
    CUSTOMER ||--o{ PREFERRED_STORE_SWITCH_ATTEMPT : initiates
    EMPLOYEE ||--o{ STORE_ROLE_ASSIGNMENT : holds_store_role
    EMPLOYEE ||--o{ GLOBAL_ROLE_ASSIGNMENT : holds_global_role
    EMPLOYEE ||--o{ EMPLOYEE_PROVISIONING_ATTEMPT : requests
    EMPLOYEE ||--o{ EMPLOYEE_LIFECYCLE_SYNC_TASK : queues_sync
    EMPLOYEE ||--o{ EMPLOYEE_LIFECYCLE_AUDIT_LOG : audits

    CUSTOMER {
        uuid id PK "Application-owned UUID (DEFAULT gen_random_uuid())"
        text identity_issuer "OIDC issuer URI (NOT NULL)"
        text identity_subject "Opaque OIDC sub string (NOT NULL)"
        varchar email UK
        varchar first_name
        varchar last_name
        varchar phone_number
        uuid preferred_store_id "Nullable during onboarding only; no cross-DB FK"
        timestamptz preferred_store_updated_at
        integer preferred_store_version
        boolean is_active
        timestamptz created_at
        timestamptz updated_at
    }

    EMPLOYEE {
        uuid id PK "Application-owned UUID (DEFAULT gen_random_uuid())"
        text identity_issuer "OIDC issuer URI (NOT NULL)"
        text identity_subject "Opaque OIDC sub string (NOT NULL)"
        varchar email UK
        varchar first_name
        varchar last_name
        varchar phone_number
        varchar employee_code UK
        varchar account_status "PENDING_INVITATION | ACTIVE | INACTIVE"
        bigint lifecycle_version "Monotonic counter incremented on every lifecycle change"
        timestamptz invitation_sent_at
        timestamptz activated_at
        timestamptz deactivated_at
        uuid deactivated_by_employee_id FK
        uuid created_by_employee_id FK
        timestamptz created_at
        timestamptz updated_at
    }

    SYSTEM_BOOTSTRAP_STATE {
        varchar bootstrap_key PK "'INITIAL_SUPER_ADMIN'"
        uuid bootstrapped_employee_id FK
        text identity_issuer
        text identity_subject
        timestamptz completed_at
    }

    EMPLOYEE_PROVISIONING_ATTEMPT {
        uuid id PK
        uuid requesting_employee_id FK
        uuid idempotency_key
        varchar request_hash
        varchar target_email
        varchar target_first_name
        varchar target_last_name
        varchar target_phone_number
        varchar target_employee_code
        varchar requested_role_name
        uuid requested_store_id
        text keycloak_issuer
        text keycloak_subject
        uuid keycloak_provisioning_correlation_id
        uuid employee_id
        varchar status "PENDING|KEYCLOAK_CREATED|EMPLOYEE_PERSISTED|COMPLETED|COMPENSATING|REJECTED|FAILED"
        integer attempt_count
        timestamptz next_retry_at
        varchar failure_reason
        varchar worker_owner
        timestamptz lease_expires_at
        integer attempt_version
        timestamptz expires_at
        timestamptz created_at
        timestamptz updated_at
    }

    EMPLOYEE_LIFECYCLE_SYNC_TASK {
        uuid id PK
        uuid employee_id FK
        uuid operation_id
        bigint expected_lifecycle_version
        varchar operation_type "DEACTIVATE_KEYCLOAK|REACTIVATE_KEYCLOAK|RESEND_INVITATION"
        boolean intended_keycloak_enabled "FALSE|TRUE|NULL"
        varchar status "PENDING|COMPLETED|SUPERSEDED|FAILED"
        integer attempt_count
        timestamptz next_retry_at
        varchar failure_reason
        varchar worker_owner
        timestamptz lease_expires_at
        integer task_version
        timestamptz created_at
        timestamptz updated_at
    }

    EMPLOYEE_LIFECYCLE_AUDIT_LOG {
        uuid id PK
        uuid employee_id FK
        varchar event_type "BOOTSTRAP_CREATED|PROVISIONED|INVITATION_SENT|ACTIVATED|DEACTIVATED|REACTIVATED"
        varchar from_status
        varchar to_status
        uuid actor_employee_id
        varchar actor_type "EMPLOYEE|SYSTEM_BOOTSTRAP|RECOVERY_WORKER"
        varchar reason
        uuid correlation_id
        timestamptz created_at
    }

    PREFERRED_STORE_SWITCH_ATTEMPT {
        uuid id PK
        uuid customer_id FK
        uuid operation_id
        varchar request_hash
        uuid from_store_id
        uuid to_store_id
        integer expected_store_version
        integer expected_cart_version
        boolean confirm_clear
        uuid fencing_token
        varchar status "PENDING|CART_RESET_CONFIRMED|PREFERRED_STORE_UPDATED|COMPLETED|REJECTED|FAILED"
        varchar failure_reason
        varchar worker_owner
        timestamptz lease_expires_at
        integer attempt_version
        timestamptz expires_at
        timestamptz created_at
        timestamptz updated_at
    }

    STORE_ROLE_ASSIGNMENT {
        uuid id PK
        uuid employee_id FK
        uuid store_id "Logical ref to store-management; no cross-DB FK"
        varchar role_name "shop_worker | store_manager"
        boolean is_active
        uuid assigned_by_employee_id
        timestamptz assigned_at
        uuid revoked_by_employee_id
        timestamptz revoked_at
    }

    GLOBAL_ROLE_ASSIGNMENT {
        uuid id PK
        uuid employee_id FK
        varchar role_name "super_admin"
        boolean is_active
        uuid assigned_by_employee_id
        timestamptz assigned_at
        uuid revoked_by_employee_id
        timestamptz revoked_at
    }

    CUSTOMER_GARAGE_VEHICLE {
        uuid id PK
        uuid customer_id FK
        smallint year
        varchar make
        varchar model
        varchar trim
        varchar license_plate
        varchar vin
        boolean is_primary
        boolean is_deleted
        timestamptz deleted_at
        timestamptz created_at
    }
```

---

## 2. Relational DDL Specifications (`identity_access` Schema — **NOT EXECUTED**)

```sql
-- 1. Customer Profiles (Self-registered shoppers; application-owned UUID PK; mutually exclusive with employees)
CREATE TABLE identity_access.customers (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    identity_issuer TEXT NOT NULL,
    identity_subject TEXT NOT NULL,
    email VARCHAR(255) NOT NULL UNIQUE,
    first_name VARCHAR(100) NOT NULL,
    last_name VARCHAR(100) NOT NULL,
    phone_number VARCHAR(32),
    preferred_store_id UUID, -- Logical reference to store_management.store_branches(id); NULL only until onboarding completes or after FAILED switch reconciliation
    preferred_store_updated_at TIMESTAMPTZ,
    preferred_store_version INTEGER NOT NULL DEFAULT 0,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_customers_oidc_identity UNIQUE (identity_issuer, identity_subject)
);

CREATE INDEX idx_customers_preferred_store ON identity_access.customers (preferred_store_id)
    WHERE preferred_store_id IS NOT NULL;
CREATE INDEX idx_customers_active ON identity_access.customers (id) WHERE is_active = TRUE;

-- 2. Employee Profiles (Admin/manager provisioned or restricted bootstrap only; account_status replaces is_active)
CREATE TABLE identity_access.employees (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    identity_issuer TEXT NOT NULL,
    identity_subject TEXT NOT NULL,
    email VARCHAR(255) NOT NULL UNIQUE,
    first_name VARCHAR(100) NOT NULL,
    last_name VARCHAR(100) NOT NULL,
    phone_number VARCHAR(32),
    employee_code VARCHAR(64) UNIQUE,
    account_status VARCHAR(32) NOT NULL DEFAULT 'PENDING_INVITATION'
        CHECK (account_status IN ('PENDING_INVITATION', 'ACTIVE', 'INACTIVE')),
    lifecycle_version BIGINT NOT NULL DEFAULT 0,
    invitation_sent_at TIMESTAMPTZ,
    activated_at TIMESTAMPTZ,
    deactivated_at TIMESTAMPTZ,
    deactivated_by_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    created_by_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_employees_oidc_identity UNIQUE (identity_issuer, identity_subject)
);

CREATE INDEX idx_employees_active ON identity_access.employees (id) WHERE account_status = 'ACTIVE';
CREATE INDEX idx_employees_status ON identity_access.employees (account_status);

-- 2b. Durable Initial Bootstrap Completion State (P11-DEC-09; prevents re-bootstrap if admins become INACTIVE)
CREATE TABLE identity_access.system_bootstrap_state (
    bootstrap_key VARCHAR(64) PRIMARY KEY CHECK (bootstrap_key = 'INITIAL_SUPER_ADMIN'),
    bootstrapped_employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE RESTRICT,
    identity_issuer TEXT NOT NULL,
    identity_subject TEXT NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 3. Durable Employee Provisioning Attempts (P11-DEC-06, P11-DEC-07; zero passwords or invitation tokens)
CREATE TABLE identity_access.employee_provisioning_attempts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    requesting_employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE RESTRICT,
    idempotency_key UUID NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    target_email VARCHAR(255) NOT NULL,
    target_first_name VARCHAR(100) NOT NULL,
    target_last_name VARCHAR(100) NOT NULL,
    target_phone_number VARCHAR(32),
    target_employee_code VARCHAR(64),
    requested_role_name VARCHAR(32) NOT NULL CHECK (requested_role_name IN ('shop_worker', 'store_manager', 'super_admin')),
    requested_store_id UUID, -- Required for shop_worker/store_manager; NULL for super_admin
    keycloak_issuer TEXT,
    keycloak_subject TEXT,
    keycloak_provisioning_correlation_id UUID NOT NULL DEFAULT gen_random_uuid(),
    employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN (
        'PENDING',
        'KEYCLOAK_CREATED',
        'EMPLOYEE_PERSISTED',
        'COMPLETED',
        'COMPENSATING',
        'REJECTED',
        'FAILED'
    )),
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ,
    failure_reason VARCHAR(256),
    worker_owner VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    attempt_version INTEGER NOT NULL DEFAULT 0,
    expires_at TIMESTAMPTZ NOT NULL, -- 90-day terminal retention boundary; 24h active idempotency replay
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_emp_provisioning_idempotency UNIQUE (requesting_employee_id, idempotency_key)
);

CREATE UNIQUE INDEX uq_active_provisioning_email
    ON identity_access.employee_provisioning_attempts (LOWER(target_email))
    WHERE status IN ('PENDING', 'KEYCLOAK_CREATED', 'EMPLOYEE_PERSISTED', 'COMPENSATING');

CREATE INDEX idx_provisioning_recovery_poll
    ON identity_access.employee_provisioning_attempts (status, next_retry_at, lease_expires_at)
    WHERE status IN ('PENDING', 'KEYCLOAK_CREATED', 'EMPLOYEE_PERSISTED', 'COMPENSATING');

-- 4. Durable Employee Lifecycle Sync Tasks (Versioned Keycloak disable/session revoke, re-enable, resend invite; P11-DEC-10)
CREATE TABLE identity_access.employee_lifecycle_sync_tasks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE CASCADE,
    operation_id UUID NOT NULL DEFAULT gen_random_uuid(),
    expected_lifecycle_version BIGINT NOT NULL,
    operation_type VARCHAR(32) NOT NULL CHECK (operation_type IN (
        'DEACTIVATE_KEYCLOAK',
        'REACTIVATE_KEYCLOAK',
        'RESEND_INVITATION'
    )),
    intended_keycloak_enabled BOOLEAN, -- FALSE for DEACTIVATE_KEYCLOAK, TRUE for REACTIVATE_KEYCLOAK, NULL for RESEND_INVITATION
    status VARCHAR(24) NOT NULL CHECK (status IN ('PENDING', 'COMPLETED', 'SUPERSEDED', 'FAILED')),
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    failure_reason VARCHAR(256),
    worker_owner VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    task_version INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_lifecycle_sync_employee_op UNIQUE (employee_id, operation_id)
);

CREATE INDEX idx_lifecycle_sync_poll
    ON identity_access.employee_lifecycle_sync_tasks (status, next_retry_at, lease_expires_at)
    WHERE status = 'PENDING';

-- 5. Employee Lifecycle Audit Log (Immutable lifecycle history; P11-DEC-08, P11-DEC-09, P11-DEC-10)
CREATE TABLE identity_access.employee_lifecycle_audit_log (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE RESTRICT,
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN (
        'BOOTSTRAP_CREATED',
        'PROVISIONED',
        'INVITATION_SENT',
        'ACTIVATED',
        'DEACTIVATED',
        'REACTIVATED'
    )),
    from_status VARCHAR(32),
    to_status VARCHAR(32) NOT NULL,
    actor_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE RESTRICT,
    actor_type VARCHAR(32) NOT NULL CHECK (actor_type IN ('EMPLOYEE', 'SYSTEM_BOOTSTRAP', 'RECOVERY_WORKER')),
    reason VARCHAR(256),
    correlation_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_emp_audit_employee ON identity_access.employee_lifecycle_audit_log (employee_id, created_at DESC);

-- 6. Durable Preferred-Store Switch Attempts (P11-DEC-04, P11-DEC-20, P11-DEC-21)
CREATE TABLE identity_access.preferred_store_switch_attempts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id UUID NOT NULL REFERENCES identity_access.customers(id) ON DELETE CASCADE,
    operation_id UUID NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    from_store_id UUID,
    to_store_id UUID NOT NULL,
    expected_store_version INTEGER NOT NULL,
    expected_cart_version INTEGER NOT NULL,
    confirm_clear BOOLEAN NOT NULL DEFAULT FALSE,
    fencing_token UUID NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN (
        'PENDING',
        'CART_RESET_CONFIRMED',
        'PREFERRED_STORE_UPDATED',
        'RECONCILING_ABORT',
        'COMPLETED',
        'REJECTED',
        'FAILED'
    )),
    reconciled_store_id UUID,
    cart_reset_applied_at TIMESTAMPTZ,
    fence_released_at TIMESTAMPTZ,
    failure_reason VARCHAR(128),
    worker_owner VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    attempt_version INTEGER NOT NULL DEFAULT 0,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_store_switch_customer_operation UNIQUE (customer_id, operation_id)
);

CREATE UNIQUE INDEX uq_active_store_switch_customer
    ON identity_access.preferred_store_switch_attempts (customer_id)
    WHERE status IN ('PENDING', 'CART_RESET_CONFIRMED', 'PREFERRED_STORE_UPDATED', 'RECONCILING_ABORT');

CREATE INDEX idx_store_switch_recovery_poll
    ON identity_access.preferred_store_switch_attempts (status, lease_expires_at, expires_at)
    WHERE status IN ('PENDING', 'CART_RESET_CONFIRMED', 'PREFERRED_STORE_UPDATED', 'RECONCILING_ABORT');

-- 7. Store-Scoped Employee Role Assignments (References application-owned employees.id)
CREATE TABLE identity_access.store_role_assignments (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE CASCADE,
    store_id UUID NOT NULL, -- Logical reference to store_management.store_branches(id); no cross-DB FK
    role_name VARCHAR(32) NOT NULL CHECK (role_name IN ('shop_worker', 'store_manager')),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    assigned_by_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    assigned_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_by_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    revoked_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX uq_active_employee_store_role
    ON identity_access.store_role_assignments (employee_id, store_id, role_name)
    WHERE is_active = TRUE;
CREATE INDEX idx_store_roles_store_active
    ON identity_access.store_role_assignments (store_id, employee_id)
    WHERE is_active = TRUE;

-- 8. Global Employee Role Assignments (super_admin; never grantable by store_manager)
CREATE TABLE identity_access.global_role_assignments (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE CASCADE,
    role_name VARCHAR(32) NOT NULL CHECK (role_name IN ('super_admin')),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    assigned_by_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    assigned_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_by_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    revoked_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX uq_active_employee_global_role
    ON identity_access.global_role_assignments (employee_id, role_name)
    WHERE is_active = TRUE;

-- 9. Customer Virtual Garage Vehicles (Owned strictly by customers.id)
CREATE TABLE identity_access.customer_garage_vehicles (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id UUID NOT NULL REFERENCES identity_access.customers(id) ON DELETE CASCADE,
    year SMALLINT NOT NULL,
    make VARCHAR(64) NOT NULL,
    model VARCHAR(64) NOT NULL,
    trim VARCHAR(64),
    license_plate VARCHAR(32),
    vin VARCHAR(17),
    is_primary BOOLEAN NOT NULL DEFAULT FALSE,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    deleted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_garage_customer_active
    ON identity_access.customer_garage_vehicles (customer_id)
    WHERE is_deleted = FALSE;
```

---

## 3. Invariants, Retention & Concurrency Controls (`P11-DEC-01`–`P11-DEC-10`)

1. **OIDC `(identity_issuer, identity_subject)` Identity Mapping & Exclusivity (`P11-DEC-01`, `P11-DEC-05`)**:
   - `customers.id` and `employees.id` are application-owned UUIDs (`DEFAULT gen_random_uuid()`). OIDC `sub` is treated as opaque `TEXT NOT NULL`. No automatic email-based linking and no shared profile/registry table.
   - All customer (`ACT-IDN-001`) and employee (`ACT-IDN-008`, bootstrap) creation paths acquire `pg_advisory_xact_lock(hashtextextended(octet_length(identity_issuer)::text || ':' || identity_issuer || ':' || octet_length(identity_subject)::text || ':' || identity_subject, 0))` **before** checking either table in `READ COMMITTED`, ensuring visibility of all previously committed creations.
   - **Customer Profile Ownership & Sync (`P11-DEC-23`)**: `ACT-IDN-001` initializes `first_name`, `last_name`, and verified `email`; subsequent `ACT-IDN-001` syncs never overwrite `first_name`, `last_name`, or `phone_number`, and never allow older JWT claims (`iat`) to overwrite newer verified `email`. `ACT-IDN-017` (`PATCH /api/v1/identity/customers/me`) mutates only `first_name`, `last_name`, `phone_number`, and `updated_at` under row-level locking.
2. **Employee Lifecycle, Serialization & Authorization Freshness (`P11-DEC-08`, `P11-DEC-09`, `P11-DEC-10`, `SEC-05`)**:
   - `employees.account_status` (`PENDING_INVITATION` | `ACTIVE` | `INACTIVE`) + monotonic `lifecycle_version` replaces `is_active`. Only `ACTIVE` employees pass `ACT-IDN-004` and protected employee endpoints; `INACTIVE` and `PENDING_INVITATION` fail closed even if an unexpired Keycloak JWT is presented.
   - **Deterministic Advisory-Lock Ordering (`P11-DEC-18`)**:
     1. Initial `super_admin` bootstrap acquires global `'identity-access:initial-super-admin-bootstrap'` **first**, then `(iss, sub)` advisory lock **second**, and checks `system_bootstrap_state` (so bootstrap never re-opens if admins become `INACTIVE`).
     2. Operations affecting the global `super_admin` invariant (`ACT-IDN-012` grant/revocation, `ACT-IDN-013` `super_admin` deactivation) acquire shared `'identity-access:global-super-admin-guard'` **first**.
     3. Administrative mutations (`ACT-IDN-002`, `003`, `012`, `013`, `014`) acquire `'emp-authz:{employee_id}'` for **both** `caller_id` and `target_id` in canonical UUID ascending order (once when `caller_id == target_id`), followed by deterministic `SELECT ... FOR UPDATE` row locks on target `employees` and active role rows, and revalidate caller `ACTIVE` status/authorization and target eligibility before mutating. (`ACT-IDN-008` TX 2 acquires `'emp-authz:{caller_id}'` and `(iss, sub)` advisory lock to revalidate caller authorization after Keycloak Admin API creation.)
     4. Never hold database transactions or row locks open across external REST calls (`store-management` or Keycloak Admin API); perform external calls outside the DB TX and revalidate authorization inside the final local mutation TX.
   - Terminal `employee_provisioning_attempts` rows are retained for **90 days** (`expires_at`), with `Idempotency-Key` replay guaranteed across the active + 24-hour idempotency window. Passwords and invitation tokens are **never** stored.
   - **Lifecycle audit retention and access** ([ADR 002](../../../../decisions/002-employee-lifecycle-audit-integrity.md)). The application runtime role may read and append audit events. The audit subject and any recorded employee actor are retained while referenced. Events may have a null actor, and existing attribution is preserved. Audit records have no automatic purge in this design.
3. **Worker Concurrency & Lifecycle Reconciliation (`EmployeeProvisioningRecoveryJob`, `EmployeeLifecycleSyncJob`, `StoreSwitchRecoveryJob`)**:
   - All background workers claim pending rows via `SKIP LOCKED` + conditional `UPDATE` setting `worker_owner`, `lease_expires_at = clock_timestamp() + INTERVAL '30 seconds'`, and incrementing `attempt_version` / `task_version`. Stale workers fail 0-row CAS guards.
   - `employee_lifecycle_sync_tasks` records `operation_id`, `expected_lifecycle_version`, and `intended_keycloak_enabled`. Newer lifecycle transitions mark older `PENDING` tasks `SUPERSEDED`; after any Keycloak HTTP call, workers re-read `employees.lifecycle_version` and mark stale tasks `SUPERSEDED` + enqueue reconciliation if a newer transition occurred mid-flight. *(Local PostgreSQL invariants are ACID-guaranteed; Keycloak convergence is eventually consistent and self-reconciling.)*

---

## 4. Transactional Outbox & Consumer Inbox (`identity_access` Schema — Part 1 Baseline)

- **Service-Owned Flyway Instantiation**: Instantiates `identity_access.outbox_event` and `identity_access.consumer_inbox` via `backend/services/identity-access/src/main/resources/db/migration/V*.sql`.
- **Canonical Schema Reference**: Follow the exact `outbox_event` / `consumer_inbox` DDL, T1/T2/T3 boundaries, and retry rules in [`../events-and-projections.md`](../events-and-projections.md).
