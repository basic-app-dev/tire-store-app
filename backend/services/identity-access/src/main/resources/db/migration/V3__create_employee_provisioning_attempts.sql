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
