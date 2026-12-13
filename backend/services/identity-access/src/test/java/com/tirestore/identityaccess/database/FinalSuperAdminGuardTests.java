package com.tirestore.identityaccess.database;

import java.util.UUID;
import java.util.concurrent.Executors;

import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException;
import com.tirestore.identityaccess.employee.authorization.FinalSuperAdminGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.IllegalTransactionStateException;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.INACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.PENDING_INVITATION;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.ASSIGNMENT_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.CANNOT_DEACTIVATE_LAST_SUPER_ADMIN;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.FORBIDDEN;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_TARGET_STATUS;
import static com.tirestore.identityaccess.employee.role.GlobalRole.SUPER_ADMIN;
import static com.tirestore.identityaccess.employee.role.StoreRole.SHOP_WORKER;
import static com.tirestore.identityaccess.employee.role.StoreRole.STORE_MANAGER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FinalSuperAdminGuardTests extends AuthorizationDatabaseTestSupport {

    @BeforeEach
    void resetGlobalAssignments() {
        jdbc.update("DELETE FROM identity_access.global_role_assignments");
    }

    @Test
    void countsOnlyActiveEmployeesWithAnActiveGlobalAssignment() {
        UUID last = employee(ACTIVE);
        UUID lastRole = grantSuperAdmin(last);
        UUID inactiveRole = grantSuperAdmin(employee(INACTIVE));
        grantSuperAdmin(employee(PENDING_INVITATION));
        revokeGlobalRole(grantSuperAdmin(employee(ACTIVE)));
        grantStoreRole(employee(ACTIVE), UUID.randomUUID(), STORE_MANAGER);

        denied(CANNOT_DEACTIVATE_LAST_SUPER_ADMIN, () -> transaction.executeWithoutResult(status ->
                guard().requireDeactivation(last, last)));
        denied(CANNOT_DEACTIVATE_LAST_SUPER_ADMIN, () -> transaction.executeWithoutResult(status ->
                guard().requireGlobalRoleRevocation(last, last, lastRole)));

        UUID inactive = jdbc.queryForObject("""
                SELECT employee_id FROM identity_access.global_role_assignments WHERE id = ?
                """, UUID.class, inactiveRole);
        transaction.executeWithoutResult(status -> {
            guard().requireGlobalRoleRevocation(last, inactive, inactiveRole);
            revokeGlobalRole(inactiveRole);
        });
        assertThat(activeAdminCount()).isEqualTo(1);
    }

    @Test
    void unrelatedDeactivationSucceedsWithoutAnyGlobalAdministrator() {
        UUID manager = employee(ACTIVE);
        UUID worker = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        grantStoreRole(manager, store, STORE_MANAGER);
        grantStoreRole(worker, store, SHOP_WORKER);

        transaction.executeWithoutResult(status -> {
            guard().requireDeactivation(manager, worker);
            deactivate(worker);
        });

        assertThat(accountStatus(worker)).isEqualTo(INACTIVE.name());
        assertThat(activeAdminCount()).isZero();
    }

    @Test
    void globalOperationsRequireActiveGlobalAuthorityAndValidateGrantStateAndAssignmentOwner() {
        UUID admin = employee(ACTIVE);
        UUID adminRole = grantSuperAdmin(admin);
        UUID active = employee(ACTIVE);
        UUID pending = employee(PENDING_INVITATION);
        UUID inactive = employee(INACTIVE);
        UUID manager = employee(ACTIVE);
        grantStoreRole(manager, UUID.randomUUID(), STORE_MANAGER);
        grantSuperAdmin(pending);
        grantSuperAdmin(inactive);

        assertThrows(IllegalTransactionStateException.class, () -> guard().requireGlobalRoleGrant(admin, active, SUPER_ADMIN));
        for (UUID unauthorized : new UUID[]{manager, pending, inactive}) {
            denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                    guard().requireGlobalRoleGrant(unauthorized, active, SUPER_ADMIN)));
            denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                    guard().requireGlobalRoleRevocation(unauthorized, admin, adminRole)));
        }
        for (UUID ineligible : new UUID[]{pending, inactive}) {
            denied(INVALID_TARGET_STATUS, () -> transaction.executeWithoutResult(status ->
                    guard().requireGlobalRoleGrant(admin, ineligible, SUPER_ADMIN)));
        }
        denied(ASSIGNMENT_NOT_FOUND, () -> transaction.executeWithoutResult(status ->
                guard().requireGlobalRoleRevocation(admin, active, adminRole)));

        transaction.executeWithoutResult(status -> {
            guard().requireGlobalRoleGrant(admin, active, SUPER_ADMIN);
            grantSuperAdmin(active);
        });
        assertThat(activeAdminCount()).isEqualTo(2);
    }

    @Test
    void selfRevocationCommitsAndRemovesGlobalAuthority() {
        UUID revokingAdmin = employee(ACTIVE);
        UUID assignment = grantSuperAdmin(revokingAdmin);
        UUID remainingAdmin = employee(ACTIVE);
        grantSuperAdmin(remainingAdmin);
        assertThat(activeAdminCount()).isEqualTo(2);

        transaction.executeWithoutResult(status -> {
            guard().requireGlobalRoleRevocation(revokingAdmin, revokingAdmin, assignment);
            assertThat(jdbc.update("""
                    UPDATE identity_access.global_role_assignments
                    SET is_active = FALSE, revoked_at = now(), revoked_by_employee_id = ?
                    WHERE id = ? AND is_active
                    """, revokingAdmin, assignment)).isEqualTo(1);
        });

        assertThat(jdbc.queryForMap("""
                SELECT employee_id, role_name, is_active, revoked_at, revoked_by_employee_id
                FROM identity_access.global_role_assignments
                WHERE id = ?
                """, assignment))
                .containsEntry("employee_id", revokingAdmin)
                .containsEntry("role_name", SUPER_ADMIN.value())
                .containsEntry("is_active", false)
                .containsEntry("revoked_by_employee_id", revokingAdmin)
                .hasEntrySatisfying("revoked_at", revokedAt -> assertThat(revokedAt).isNotNull());
        assertThat(accountStatus(revokingAdmin)).isEqualTo(ACTIVE.name());
        assertThat(activeAdminCount()).isEqualTo(1);

        denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                guard().requireGlobalRoleGrant(revokingAdmin, revokingAdmin, SUPER_ADMIN)));
        transaction.executeWithoutResult(status ->
                guard().requireGlobalRoleGrant(remainingAdmin, revokingAdmin, SUPER_ADMIN));
    }

    @Test
    void aRolledBackRemovalPreservesBothAdminsAndReleasesTheGlobalLock() {
        UUID first = employee(ACTIVE);
        UUID second = employee(ACTIVE);
        UUID firstRole = grantSuperAdmin(first);
        grantSuperAdmin(second);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = transaction.execute(status -> {
                guard().requireGlobalRoleRevocation(first, first, firstRole);
                revokeGlobalRole(firstRole);
                var work = startTransaction(executor, () -> {
                    guard().requireDeactivation(second, second);
                    return activeAdminCount();
                });
                awaitAdvisoryWait(work);
                status.setRollbackOnly();
                return work;
            });
            assertThat(waiter.result()).isEqualTo(2);
        }
        assertThat(activeAdminCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentDeactivationAndRemovalProtectTheLastActiveAdmin(boolean secondRevokesRole) {
        UUID first = employee(ACTIVE);
        UUID second = employee(ACTIVE);
        grantSuperAdmin(first);
        UUID secondRole = grantSuperAdmin(second);
        assertThat(activeAdminCount()).isEqualTo(2);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = transaction.execute(status -> {
                guard().requireDeactivation(first, first);
                assertThat(jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_locks WHERE pid = pg_backend_pid() AND locktype = 'advisory'
                            AND granted AND objsubid = 1
                            AND classid::bigint = ((hashtextextended('identity-access:global-super-admin-guard', 0) >> 32) & 4294967295)
                            AND objid::bigint = (hashtextextended('identity-access:global-super-admin-guard', 0) & 4294967295)
                        )
                        """, Boolean.class)).isTrue();
                var work = startTransaction(executor, () -> {
                    if (secondRevokesRole) {
                        guard().requireGlobalRoleRevocation(second, second, secondRole);
                        revokeGlobalRole(secondRole);
                    } else {
                        guard().requireDeactivation(second, second);
                        deactivate(second);
                    }
                    return true;
                });
                awaitAdvisoryWait(work);
                assertThat(tryEmployeeLock(second)).isTrue();
                deactivate(first);
                return work;
            });
            assertThatThrownBy(waiter::result).hasCauseInstanceOf(EmployeeAuthorizationException.class)
                    .satisfies(failure -> assertThat(((EmployeeAuthorizationException) failure.getCause()).getCode())
                            .isEqualTo(CANNOT_DEACTIVATE_LAST_SUPER_ADMIN));
        }

        assertThat(accountStatus(first)).isEqualTo(INACTIVE.name());
        assertThat(accountStatus(second)).isEqualTo(ACTIVE.name());
        assertThat(jdbc.queryForObject("SELECT is_active FROM identity_access.global_role_assignments WHERE id = ?",
                Boolean.class, secondRole)).isTrue();
        long remaining = activeAdminCount();
        assertThat(remaining).isEqualTo(1);
        System.out.printf("Deactivation vs %s: 1 committed removal, 1 rejection (%s), %d ACTIVE super_admin remains%n",
                secondRevokesRole ? "role revocation" : "deactivation",
                CANNOT_DEACTIVATE_LAST_SUPER_ADMIN, remaining);
    }

    @Test
    void deactivationReclassifiesTheTargetAfterAContendedGlobalGrant() {
        UUID admin = employee(ACTIVE);
        UUID manager = employee(ACTIVE);
        UUID target = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        grantSuperAdmin(admin);
        grantStoreRole(manager, store, STORE_MANAGER);
        grantStoreRole(target, store, SHOP_WORKER);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = transaction.execute(status -> {
                guard().requireGlobalRoleGrant(admin, target, SUPER_ADMIN);
                var work = startTransaction(executor, () -> {
                    guard().requireDeactivation(manager, target);
                    deactivate(target);
                    return true;
                });
                awaitAdvisoryWait(work);
                grantSuperAdmin(target);
                return work;
            });
            assertThatThrownBy(waiter::result).hasCauseInstanceOf(EmployeeAuthorizationException.class)
                    .satisfies(failure -> assertThat(((EmployeeAuthorizationException) failure.getCause()).getCode())
                            .isEqualTo(FORBIDDEN));
        }
        assertThat(accountStatus(target)).isEqualTo(ACTIVE.name());
        assertThat(activeAdminCount()).isEqualTo(2);
    }

    private String accountStatus(UUID employee) {
        return jdbc.queryForObject("SELECT account_status FROM identity_access.employees WHERE id = ?", String.class, employee);
    }

    private long activeAdminCount() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM identity_access.employees employee
                WHERE employee.account_status = 'ACTIVE'
                  AND EXISTS (SELECT 1 FROM identity_access.global_role_assignments assignment
                              WHERE assignment.employee_id = employee.id AND assignment.role_name = 'super_admin'
                                AND assignment.is_active)
                """, Long.class);
    }

    private FinalSuperAdminGuard guard() {
        return context.getBean(FinalSuperAdminGuard.class);
    }
}
