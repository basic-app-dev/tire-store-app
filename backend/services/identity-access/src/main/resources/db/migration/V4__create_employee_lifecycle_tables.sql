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
    actor_employee_id UUID REFERENCES identity_access.employees(id) ON DELETE SET NULL,
    actor_type VARCHAR(32) NOT NULL CHECK (actor_type IN ('EMPLOYEE', 'SYSTEM_BOOTSTRAP', 'RECOVERY_WORKER')),
    reason VARCHAR(256),
    correlation_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_emp_audit_employee ON identity_access.employee_lifecycle_audit_log (employee_id, created_at DESC);
