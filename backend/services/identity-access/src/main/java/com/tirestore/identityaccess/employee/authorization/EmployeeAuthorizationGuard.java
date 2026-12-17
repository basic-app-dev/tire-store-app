package com.tirestore.identityaccess.employee.authorization;

import java.util.UUID;

import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationLock.LockedEmployee;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationLock.LockedEmployees;
import com.tirestore.identityaccess.employee.role.GlobalRole;
import com.tirestore.identityaccess.employee.role.StoreRole;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository.LockedAssignment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.INACTIVE;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.ASSIGNMENT_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.EMPLOYEE_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.FORBIDDEN;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_INPUT;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_TARGET_STATUS;

/**
 * Internal policy for application employee UUIDs obtained through trusted server-side identity resolution.
 * Invoke the matching guard once, before acquiring mutation locks or changing data, then mutate in the same
 * READ COMMITTED write transaction. Keep external calls outside that transaction.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class EmployeeAuthorizationGuard {

    private final EmployeeAuthorizationLock locks;

    EmployeeAuthorizationGuard(EmployeeAuthorizationLock locks) {
        this.locks = locks;
    }

    public void requireStoreRoleGrant(UUID callerId, UUID targetId, UUID storeId, StoreRole role) {
        requireInput(storeId, role);
        LockedEmployees employees = locks.lock(callerId, targetId);
        requireStoreRoleAuthority(employees.caller(), storeId, role.value());
        if (requireTarget(employees).status() == INACTIVE) {
            throw new EmployeeAuthorizationException(INVALID_TARGET_STATUS);
        }
    }

    public void requireStoreRoleRevocation(UUID callerId, UUID targetId, UUID storeId, UUID assignmentId) {
        requireInput(storeId, assignmentId);
        LockedEmployees employees = locks.lock(callerId, targetId);
        requireActiveCaller(employees.caller());
        if (!employees.caller().isSuperAdmin() && !managesStore(employees.caller(), storeId)) {
            throw new EmployeeAuthorizationException(FORBIDDEN);
        }
        LockedAssignment assignment = requireTarget(employees).storeRoles().stream()
                .filter(role -> assignmentId.equals(role.getId()) && storeId.equals(role.getStoreId()))
                .findFirst()
                .orElseThrow(() -> new EmployeeAuthorizationException(ASSIGNMENT_NOT_FOUND));
        requireStoreRoleAuthority(employees.caller(), storeId, assignment.getRoleName());
    }

    public void requireInitialStoreRole(UUID callerId, UUID storeId, StoreRole role) {
        requireInput(storeId, role);
        requireStoreRoleAuthority(locks.lock(callerId, callerId).caller(), storeId, role.value());
    }

    public void requireInitialGlobalRole(UUID callerId, GlobalRole role) {
        requireInput(role);
        requireSuperAdmin(locks.lock(callerId, callerId).caller());
    }

    public void requireReactivation(UUID callerId, UUID targetId) {
        requireLifecycleAuthority(locks.lock(callerId, targetId), INACTIVE);
    }

    static LockedEmployee authorizeDeactivation(LockedEmployees employees) {
        // Provisional fail-closed policy pending a decision on pending invitations and already-inactive targets.
        return requireLifecycleAuthority(employees, ACTIVE);
    }

    static void requireSuperAdmin(LockedEmployee caller) {
        requireActiveCaller(caller);
        if (!caller.isSuperAdmin()) {
            throw new EmployeeAuthorizationException(FORBIDDEN);
        }
    }

    static LockedEmployee requireTarget(LockedEmployees employees) {
        if (employees.target() == null) {
            throw new EmployeeAuthorizationException(EMPLOYEE_NOT_FOUND);
        }
        return employees.target();
    }

    static void requireInput(Object... values) {
        for (Object value : values) {
            if (value == null) {
                throw new EmployeeAuthorizationException(INVALID_INPUT);
            }
        }
    }

    private static void requireActiveCaller(LockedEmployee caller) {
        if (caller == null || caller.status() != ACTIVE) {
            throw new EmployeeAuthorizationException(FORBIDDEN);
        }
    }

    private static void requireStoreRoleAuthority(LockedEmployee caller, UUID storeId, String role) {
        requireActiveCaller(caller);
        if (caller.isSuperAdmin()) {
            return;
        }
        if (!StoreRole.SHOP_WORKER.value().equals(role) || !managesStore(caller, storeId)) {
            throw new EmployeeAuthorizationException(FORBIDDEN);
        }
    }

    private static LockedEmployee requireLifecycleAuthority(LockedEmployees employees, EmployeeAccountStatus state) {
        LockedEmployee caller = employees.caller();
        requireActiveCaller(caller);
        boolean superAdmin = caller.isSuperAdmin();
        if (!superAdmin && caller.storeRoles().stream().noneMatch(
                assignment -> StoreRole.STORE_MANAGER.value().equals(assignment.getRoleName()))) {
            throw new EmployeeAuthorizationException(FORBIDDEN);
        }
        LockedEmployee target = requireTarget(employees);
        if (!superAdmin && !managesLifecycleTarget(caller, target)) {
            throw new EmployeeAuthorizationException(FORBIDDEN);
        }
        if (target.status() != state) {
            throw new EmployeeAuthorizationException(INVALID_TARGET_STATUS);
        }
        return target;
    }

    private static boolean managesLifecycleTarget(LockedEmployee caller, LockedEmployee target) {
        if (target.isSuperAdmin() || target.storeRoles().isEmpty()) {
            return false;
        }
        UUID store = target.storeRoles().getFirst().getStoreId();
        return managesStore(caller, store) && target.storeRoles().stream().allMatch(assignment ->
                store.equals(assignment.getStoreId()) && StoreRole.SHOP_WORKER.value().equals(assignment.getRoleName()));
    }

    private static boolean managesStore(LockedEmployee caller, UUID storeId) {
        return caller.storeRoles().stream().anyMatch(assignment ->
                storeId.equals(assignment.getStoreId()) && StoreRole.STORE_MANAGER.value().equals(assignment.getRoleName()));
    }
}
