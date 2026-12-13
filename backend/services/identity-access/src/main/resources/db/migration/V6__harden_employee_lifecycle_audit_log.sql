-- TIRE-184: Protect recorded lifecycle history at the application runtime boundary.
DO $migration$
BEGIN
    IF pg_catalog.to_regclass('identity_access.system_bootstrap_state') IS NULL THEN
        RAISE EXCEPTION 'Employee lifecycle audit hardening requires the V5 bootstrap state table'
            USING ERRCODE = '55000';
    END IF;
END;
$migration$;

ALTER TABLE identity_access.employee_lifecycle_audit_log
    DROP CONSTRAINT employee_lifecycle_audit_log_actor_employee_id_fkey,
    ADD CONSTRAINT employee_lifecycle_audit_log_actor_employee_id_fkey
        FOREIGN KEY (actor_employee_id) REFERENCES identity_access.employees(id) ON DELETE RESTRICT;

REVOKE ALL PRIVILEGES ON TABLE identity_access.employee_lifecycle_audit_log
    FROM PUBLIC, identity_access_app;
GRANT SELECT, INSERT ON TABLE identity_access.employee_lifecycle_audit_log
    TO identity_access_app;
