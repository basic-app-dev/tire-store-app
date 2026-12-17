package com.tirestore.identityaccess.employee.authorization;

import java.util.UUID;

import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationLock.LockedEmployee;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationLock.LockedEmployees;
import com.tirestore.identityaccess.employee.role.GlobalRole;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.ASSIGNMENT_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.CANNOT_DEACTIVATE_LAST_SUPER_ADMIN;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_TARGET_STATUS;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard.authorizeDeactivation;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard.requireInput;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard.requireSuperAdmin;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard.requireTarget;

/**
 * Entry points for cooperating global-role and deactivation writers. Call once before taking employee or row
 * locks and apply the checked mutation in the same caller-owned transaction. Writers that bypass this
 * protocol, including direct SQL, are outside the invariant's protection.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class FinalSuperAdminGuard {

    private static final String GLOBAL_LOCK = "identity-access:global-super-admin-guard";

    private final EmployeeAuthorizationLock locks;
    private final JdbcClient jdbc;

    FinalSuperAdminGuard(EmployeeAuthorizationLock locks, JdbcClient jdbc) {
        this.locks = locks;
        this.jdbc = jdbc;
    }

    public void requireDeactivation(UUID callerId, UUID targetId) {
        // A concurrent grant can change any target's classification, so take the global lock unconditionally.
        LockedEmployee target = authorizeDeactivation(locks.lock(callerId, targetId, GLOBAL_LOCK));
        if (target.isSuperAdmin()) {
            requireAnotherActiveAdmin();
        }
    }

    public void requireGlobalRoleGrant(UUID callerId, UUID targetId, GlobalRole role) {
        requireInput(role);
        LockedEmployees employees = locks.lock(callerId, targetId, GLOBAL_LOCK);
        requireSuperAdmin(employees.caller());
        if (requireTarget(employees).status() != ACTIVE) {
            throw new EmployeeAuthorizationException(INVALID_TARGET_STATUS);
        }
    }

    public void requireGlobalRoleRevocation(UUID callerId, UUID targetId, UUID assignmentId) {
        requireInput(assignmentId);
        LockedEmployees employees = locks.lock(callerId, targetId, GLOBAL_LOCK);
        requireSuperAdmin(employees.caller());
        LockedEmployee target = requireTarget(employees);
        if (!target.superAdminIds().contains(assignmentId)) {
            throw new EmployeeAuthorizationException(ASSIGNMENT_NOT_FOUND);
        }
        if (target.status() == ACTIVE) {
            requireAnotherActiveAdmin();
        }
    }

    private void requireAnotherActiveAdmin() {
        long count = jdbc.sql("""
                SELECT count(DISTINCT employee.id)
                FROM identity_access.employees employee
                JOIN identity_access.global_role_assignments assignment ON assignment.employee_id = employee.id
                WHERE employee.account_status = 'ACTIVE' AND assignment.is_active AND assignment.role_name = 'super_admin'
                """).query(Long.class).single();
        if (count < 2) {
            throw new EmployeeAuthorizationException(CANNOT_DEACTIVATE_LAST_SUPER_ADMIN);
        }
    }
}
