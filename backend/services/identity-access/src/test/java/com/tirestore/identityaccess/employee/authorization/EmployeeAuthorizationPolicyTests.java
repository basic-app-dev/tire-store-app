package com.tirestore.identityaccess.employee.authorization;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationLock.LockedEmployee;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationLock.LockedEmployees;
import com.tirestore.identityaccess.employee.role.StoreRole;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository.LockedAssignment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.INACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.PENDING_INVITATION;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.ASSIGNMENT_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.EMPLOYEE_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.FORBIDDEN;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_INPUT;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_TARGET_STATUS;
import static com.tirestore.identityaccess.employee.role.GlobalRole.SUPER_ADMIN;
import static com.tirestore.identityaccess.employee.role.StoreRole.SHOP_WORKER;
import static com.tirestore.identityaccess.employee.role.StoreRole.STORE_MANAGER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmployeeAuthorizationPolicyTests {

    private final UUID caller = UUID.randomUUID();
    private final UUID target = UUID.randomUUID();
    private final UUID store = UUID.randomUUID();
    private final UUID otherStore = UUID.randomUUID();
    private final EmployeeAuthorizationLock locks = mock(EmployeeAuthorizationLock.class);
    private final EmployeeAuthorizationGuard guard = new EmployeeAuthorizationGuard(locks);

    @Test
    void managerCanGrantAndRevokeWorkerInScope() {
        var worker = assignment(store, SHOP_WORKER);
        given(manager(ACTIVE), employee(ACTIVE, worker));

        guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER);
        guard.requireStoreRoleRevocation(caller, target, store, worker.getId());
    }

    @ParameterizedTest
    @EnumSource(value = EmployeeAccountStatus.class, names = {"INACTIVE", "PENDING_INVITATION"})
    void rejectsNonActiveCallersEvenWithManagerAndGlobalRoles(EmployeeAccountStatus status) {
        given(admin(status, assignment(store, STORE_MANAGER)), employee(ACTIVE));

        denied(FORBIDDEN, () -> guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER));
    }

    @Test
    void missingAndWorkerOnlyCallersCannotAdministerEmployees() {
        given(null, employee(ACTIVE));
        denied(FORBIDDEN, () -> guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER));

        given(employee(ACTIVE, assignment(store, SHOP_WORKER)), employee(ACTIVE));
        denied(FORBIDDEN, () -> guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER));
        denied(FORBIDDEN, () -> guard.requireInitialStoreRole(caller, store, SHOP_WORKER));
    }

    @Test
    void managerCannotChangeAssignmentsInAnotherStoreOrManageManagerRoles() {
        var worker = assignment(otherStore, SHOP_WORKER);
        var managerRole = assignment(store, STORE_MANAGER);
        given(manager(ACTIVE), employee(ACTIVE, worker, managerRole));

        denied(FORBIDDEN, () -> guard.requireStoreRoleGrant(caller, target, otherStore, SHOP_WORKER));
        denied(FORBIDDEN, () -> guard.requireStoreRoleRevocation(caller, target, otherStore, worker.getId()));
        denied(FORBIDDEN, () -> guard.requireStoreRoleGrant(caller, target, store, STORE_MANAGER));
        denied(FORBIDDEN, () -> guard.requireStoreRoleRevocation(caller, target, store, managerRole.getId()));
    }

    @Test
    void superAdminCanManageStoreManagersAndWorkersAcrossStores() {
        var managerRole = assignment(otherStore, STORE_MANAGER);
        given(admin(ACTIVE), employee(ACTIVE, managerRole));

        guard.requireStoreRoleGrant(caller, target, otherStore, SHOP_WORKER);
        guard.requireStoreRoleGrant(caller, target, otherStore, STORE_MANAGER);
        guard.requireStoreRoleRevocation(caller, target, otherStore, managerRole.getId());
    }

    @Test
    void revocationRequiresTheActiveAssignmentToBelongToTheExpectedEmployeeAndStore() {
        var worker = assignment(otherStore, SHOP_WORKER);
        given(admin(ACTIVE), employee(INACTIVE, worker));

        denied(ASSIGNMENT_NOT_FOUND, () -> guard.requireStoreRoleRevocation(caller, target, store, worker.getId()));
        denied(ASSIGNMENT_NOT_FOUND, () -> guard.requireStoreRoleRevocation(caller, target, otherStore, UUID.randomUUID()));
        guard.requireStoreRoleRevocation(caller, target, otherStore, worker.getId());
    }

    @Test
    void storeGrantAllowsPendingTargetsAndDeniesInactiveOrMissingTargets() {
        given(manager(ACTIVE), employee(PENDING_INVITATION));
        guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER);

        given(manager(ACTIVE), employee(INACTIVE));
        denied(INVALID_TARGET_STATUS, () -> guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER));

        given(manager(ACTIVE), null);
        denied(EMPLOYEE_NOT_FOUND, () -> guard.requireStoreRoleGrant(caller, target, store, SHOP_WORKER));
    }

    @Test
    void initialRoleEligibilityUsesOneScopedStoreRoleOrOneGlobalRole() {
        given(manager(ACTIVE), null);
        guard.requireInitialStoreRole(caller, store, SHOP_WORKER);
        denied(FORBIDDEN, () -> guard.requireInitialStoreRole(caller, otherStore, SHOP_WORKER));
        denied(FORBIDDEN, () -> guard.requireInitialStoreRole(caller, store, STORE_MANAGER));
        denied(FORBIDDEN, () -> guard.requireInitialGlobalRole(caller, SUPER_ADMIN));

        given(admin(ACTIVE), null);
        guard.requireInitialStoreRole(caller, otherStore, SHOP_WORKER);
        guard.requireInitialStoreRole(caller, otherStore, STORE_MANAGER);
        guard.requireInitialGlobalRole(caller, SUPER_ADMIN);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nonAdministrativeCallersReceiveForbiddenRegardlessOfLifecycleTargetExistence(boolean targetExists) {
        var worker = assignment(store, SHOP_WORKER);
        var inactiveTarget = targetExists ? employee(INACTIVE, worker) : null;
        var activeTarget = targetExists ? employee(ACTIVE, worker) : null;

        for (var actor : List.of(employee(ACTIVE), employee(ACTIVE, worker))) {
            given(actor, inactiveTarget);
            denied(FORBIDDEN, () -> guard.requireReactivation(caller, target));
            denied(FORBIDDEN, () -> EmployeeAuthorizationGuard.authorizeDeactivation(
                    new LockedEmployees(actor, activeTarget)));
        }
    }

    @Test
    void administrativeCallersReceiveEmployeeNotFoundForMissingLifecycleTargets() {
        for (var actor : List.of(manager(ACTIVE), admin(ACTIVE))) {
            given(actor, null);
            denied(EMPLOYEE_NOT_FOUND, () -> guard.requireReactivation(caller, target));
            denied(EMPLOYEE_NOT_FOUND, () -> EmployeeAuthorizationGuard.authorizeDeactivation(
                    new LockedEmployees(actor, null)));
        }
    }

    @Test
    void managerLifecycleAuthorityRequiresOneStoreAndWorkerOnlyRoles() {
        var worker = assignment(store, SHOP_WORKER);
        given(manager(ACTIVE), employee(INACTIVE, worker));
        guard.requireReactivation(caller, target);
        EmployeeAuthorizationGuard.authorizeDeactivation(new LockedEmployees(manager(ACTIVE), employee(ACTIVE, worker)));

        // Even a manager authorized at both stores cannot manage this multi-store employee's lifecycle.
        var callerWithBothStores = employee(ACTIVE, assignment(store, STORE_MANAGER), assignment(otherStore, STORE_MANAGER));
        for (LockedEmployee restricted : List.of(
                employee(INACTIVE),
                employee(INACTIVE, assignment(otherStore, SHOP_WORKER)),
                employee(INACTIVE, worker, assignment(otherStore, SHOP_WORKER)),
                employee(INACTIVE, worker, assignment(store, STORE_MANAGER)),
                admin(INACTIVE, worker))) {
            given(manager(ACTIVE), restricted);
            denied(FORBIDDEN, () -> guard.requireReactivation(caller, target));
        }
        given(callerWithBothStores, employee(INACTIVE, worker, assignment(otherStore, SHOP_WORKER)));
        denied(FORBIDDEN, () -> guard.requireReactivation(caller, target));
    }

    @ParameterizedTest
    @EnumSource(value = EmployeeAccountStatus.class, names = {"INACTIVE", "PENDING_INVITATION"})
    void provisionalDeactivationPolicyDeniesInactiveAndPendingTargets(EmployeeAccountStatus status) {
        var employees = new LockedEmployees(admin(ACTIVE), employee(status));
        denied(INVALID_TARGET_STATUS, () -> EmployeeAuthorizationGuard.authorizeDeactivation(employees));
    }

    @Test
    void onlyInactiveTargetsCanBeReactivatedAndSuperAdminCanManageUnassignedTargets() {
        given(admin(ACTIVE), employee(INACTIVE));
        guard.requireReactivation(caller, target);

        for (var state : List.of(ACTIVE, PENDING_INVITATION)) {
            given(admin(ACTIVE), employee(state));
            denied(INVALID_TARGET_STATUS, () -> guard.requireReactivation(caller, target));
        }
    }

    @Test
    void invalidRoleOrScopeInputsFailClosed() {
        denied(INVALID_INPUT, () -> guard.requireStoreRoleGrant(caller, target, store, null));
        denied(INVALID_INPUT, () -> guard.requireStoreRoleRevocation(caller, target, store, null));
        denied(INVALID_INPUT, () -> guard.requireInitialStoreRole(caller, null, SHOP_WORKER));
        denied(INVALID_INPUT, () -> guard.requireInitialGlobalRole(caller, null));
    }

    @Test
    void canonicalUuidOrderMatchesPostgresAndDeduplicatesEqualIds() {
        UUID lower = UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff");
        UUID higher = UUID.fromString("80000000-0000-0000-0000-000000000000");

        assertThat(EmployeeAuthorizationLock.orderedEmployeeIds(lower, higher)).containsExactly(lower, higher);
        assertThat(EmployeeAuthorizationLock.orderedEmployeeIds(higher, lower)).containsExactly(lower, higher);
        assertThat(EmployeeAuthorizationLock.orderedEmployeeIds(lower, lower)).containsExactly(lower);
    }

    private void given(LockedEmployee actor, LockedEmployee subject) {
        when(locks.lock(caller, target)).thenReturn(new LockedEmployees(actor, subject));
        when(locks.lock(caller, caller)).thenReturn(new LockedEmployees(actor, actor));
    }

    private LockedEmployee manager(EmployeeAccountStatus status) {
        return employee(status, assignment(store, STORE_MANAGER));
    }

    private static LockedEmployee employee(EmployeeAccountStatus status, LockedAssignment... roles) {
        return new LockedEmployee(status, Arrays.asList(roles), List.of());
    }

    private static LockedEmployee admin(EmployeeAccountStatus status, LockedAssignment... roles) {
        return new LockedEmployee(status, Arrays.asList(roles), List.of(UUID.randomUUID()));
    }

    private static LockedAssignment assignment(UUID store, StoreRole role) {
        LockedAssignment assignment = mock(LockedAssignment.class);
        when(assignment.getId()).thenReturn(UUID.randomUUID());
        when(assignment.getStoreId()).thenReturn(store);
        when(assignment.getRoleName()).thenReturn(role.value());
        return assignment;
    }

    private static void denied(Code code, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(EmployeeAuthorizationException.class,
                denial -> assertThat(denial.getCode()).isEqualTo(code));
    }
}
