-- Customer Profiles

CREATE TABLE identity_access.customers (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    identity_issuer TEXT NOT NULL,
    identity_subject TEXT NOT NULL,
    email VARCHAR(255) NOT NULL UNIQUE,
    first_name VARCHAR(100) NOT NULL,
    last_name VARCHAR(100) NOT NULL,
    phone_number VARCHAR(32),
    preferred_store_id UUID,
    preferred_store_updated_at TIMESTAMPTZ,
    preferred_store_version INTEGER NOT NULL DEFAULT 0,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_customers_oidc_identity
        UNIQUE (identity_issuer, identity_subject)
);

CREATE INDEX idx_customers_preferred_store
    ON identity_access.customers (preferred_store_id)
    WHERE preferred_store_id IS NOT NULL;

CREATE INDEX idx_customers_active
    ON identity_access.customers (id)
    WHERE is_active = TRUE;


-- Employee Profiles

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
        CHECK (account_status IN (
            'PENDING_INVITATION',
            'ACTIVE',
            'INACTIVE'
        )),
    lifecycle_version BIGINT NOT NULL DEFAULT 0,
    invitation_sent_at TIMESTAMPTZ,
    activated_at TIMESTAMPTZ,
    deactivated_at TIMESTAMPTZ,
    deactivated_by_employee_id UUID
        REFERENCES identity_access.employees(id)
        ON DELETE SET NULL,
    created_by_employee_id UUID
        REFERENCES identity_access.employees(id)
        ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_employees_oidc_identity
        UNIQUE (identity_issuer, identity_subject)
);

CREATE INDEX idx_employees_active
    ON identity_access.employees (id)
    WHERE account_status = 'ACTIVE';

CREATE INDEX idx_employees_status
    ON identity_access.employees (account_status);
