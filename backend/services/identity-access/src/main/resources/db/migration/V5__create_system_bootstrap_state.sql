-- 2b. Durable Initial Bootstrap Completion State (P11-DEC-09; prevents re-bootstrap if admins become INACTIVE)
CREATE TABLE identity_access.system_bootstrap_state (
    bootstrap_key VARCHAR(64) PRIMARY KEY CHECK (bootstrap_key = 'INITIAL_SUPER_ADMIN'),
    bootstrapped_employee_id UUID NOT NULL REFERENCES identity_access.employees(id) ON DELETE RESTRICT,
    identity_issuer TEXT NOT NULL,
    identity_subject TEXT NOT NULL,
    completed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
