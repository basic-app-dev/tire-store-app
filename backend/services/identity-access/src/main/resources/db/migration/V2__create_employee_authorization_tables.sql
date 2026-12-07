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
