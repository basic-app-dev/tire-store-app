package com.tirestore.identityaccess.database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Executors;

import com.tirestore.identityaccess.employee.Employee;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationGuard;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.ACTIVE;
import static com.tirestore.identityaccess.employee.EmployeeAccountStatus.PENDING_INVITATION;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.ASSIGNMENT_NOT_FOUND;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.FORBIDDEN;
import static com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code.INVALID_INPUT;
import static com.tirestore.identityaccess.employee.role.StoreRole.SHOP_WORKER;
import static com.tirestore.identityaccess.employee.role.StoreRole.STORE_MANAGER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmployeeAuthorizationLockTests extends AuthorizationDatabaseTestSupport {

    @Test
    void guardRequiresAnExistingWriteTransactionAtReadCommittedBeforeJpaChanges() {
        UUID caller = employee(ACTIVE);
        UUID target = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        grantStoreRole(caller, store, STORE_MANAGER);
        Runnable check = () -> guard().requireStoreRoleGrant(caller, target, store, SHOP_WORKER);

        assertThrows(IllegalTransactionStateException.class, check::run);

        var unsupported = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        unsupported.setReadOnly(true);
        assertThatThrownBy(() -> unsupported.executeWithoutResult(status -> check.run()))
                .isInstanceOf(IllegalTransactionStateException.class).hasMessageContaining("write transaction");

        unsupported.setReadOnly(false);
        unsupported.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThatThrownBy(() -> unsupported.executeWithoutResult(status -> check.run()))
                .isInstanceOf(IllegalTransactionStateException.class).hasMessageContaining("READ COMMITTED");

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            entityManager.persist(new Employee("https://employee.example.test", "unflushed", "unflushed@example.test",
                    "Pending", "Employee", null, null, null));
            check.run();
        })).isInstanceOf(IllegalTransactionStateException.class).hasMessageContaining("before changing managed entities");

        denied(INVALID_INPUT, () -> transaction.executeWithoutResult(status ->
                guard().requireStoreRoleGrant(null, target, store, SHOP_WORKER)));
        transaction.executeWithoutResult(status -> check.run());
    }

    @Test
    void postgresBacksStoreScopeActiveAssignmentsAndAssignmentOwnership() {
        UUID manager = employee(ACTIVE);
        UUID worker = employee(PENDING_INVITATION);
        UUID anotherEmployee = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        UUID anotherStore = UUID.randomUUID();
        UUID managerRole = grantStoreRole(manager, store, STORE_MANAGER);
        UUID workerRole = grantStoreRole(worker, store, SHOP_WORKER);
        UUID anotherRole = grantStoreRole(anotherEmployee, store, SHOP_WORKER);
        UUID crossStoreRole = grantStoreRole(worker, anotherStore, SHOP_WORKER);

        transaction.executeWithoutResult(status -> guard().requireStoreRoleGrant(manager, worker, store, SHOP_WORKER));
        transaction.executeWithoutResult(status -> guard().requireStoreRoleRevocation(manager, worker, store, workerRole));
        denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                guard().requireStoreRoleGrant(manager, worker, anotherStore, SHOP_WORKER)));
        denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                guard().requireStoreRoleRevocation(manager, worker, anotherStore, crossStoreRole)));
        denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                guard().requireStoreRoleGrant(manager, worker, store, STORE_MANAGER)));
        denied(ASSIGNMENT_NOT_FOUND, () -> transaction.executeWithoutResult(status ->
                guard().requireStoreRoleRevocation(manager, worker, store, anotherRole)));

        revokeStoreRole(managerRole);
        denied(FORBIDDEN, () -> transaction.executeWithoutResult(status ->
                guard().requireStoreRoleGrant(manager, worker, store, SHOP_WORKER)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reversedInputsWaitOnTheSameFirstAdvisoryLock(boolean reversed) {
        UUID lower = employee(new UUID(Long.MAX_VALUE, UUID.randomUUID().getLeastSignificantBits()), ACTIVE);
        UUID higher = employee(new UUID(Long.MIN_VALUE, UUID.randomUUID().getLeastSignificantBits()), ACTIVE);
        UUID caller = reversed ? higher : lower;
        UUID target = reversed ? lower : higher;
        UUID store = UUID.randomUUID();
        grantStoreRole(caller, store, STORE_MANAGER);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = transaction.execute(status -> {
                lockEmployee(lower);
                var work = startTransaction(executor, () -> {
                    guard().requireStoreRoleGrant(caller, target, store, SHOP_WORKER);
                    return grantStoreRole(target, store, SHOP_WORKER);
                });
                awaitAdvisoryWait(work);
                assertThat(tryEmployeeLock(higher)).isTrue();
                return work;
            });
            assertThat(jdbc.queryForObject("""
                    SELECT employee_id FROM identity_access.store_role_assignments WHERE id = ?
                    """, UUID.class, waiter.result())).isEqualTo(target);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameEmployeeSharesOneAdvisoryKeyUntilCommitOrRollback(boolean rollback) {
        UUID caller = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        grantStoreRole(caller, store, STORE_MANAGER);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = transaction.execute(status -> {
                guard().requireStoreRoleGrant(caller, caller, store, SHOP_WORKER);
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM pg_locks WHERE pid = pg_backend_pid() AND locktype = 'advisory' AND granted
                        """, Long.class)).isEqualTo(1);
                var work = startTransaction(executor, () -> {
                    guard().requireStoreRoleGrant(caller, caller, store, SHOP_WORKER);
                    return grantStoreRole(caller, store, SHOP_WORKER);
                });
                awaitAdvisoryWait(work);
                if (rollback) {
                    status.setRollbackOnly();
                }
                return work;
            });
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM identity_access.store_role_assignments WHERE id = ?
                    """, Long.class, waiter.result())).isEqualTo(1);
        }
    }

    @Test
    void jdbcAndJpaUseOneBackendAndHoldActualForUpdateOnEmployeeAndActiveRoleRows() throws SQLException {
        UUID caller = employee(ACTIVE);
        UUID target = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        UUID callerRole = grantSuperAdmin(caller);
        UUID targetRole = grantStoreRole(target, store, SHOP_WORKER);
        UUID historical = grantStoreRole(target, store, STORE_MANAGER);
        revokeStoreRole(historical);

        try (Connection other = runtimeConnection()) {
            transaction.executeWithoutResult(status -> {
                guard().requireStoreRoleGrant(caller, target, store, SHOP_WORKER);
                assertThat(((Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult())
                        .intValue()).isEqualTo(backendPid());
                assertRowLocked(other, "employees", caller);
                assertRowLocked(other, "employees", target);
                assertRowLocked(other, "global_role_assignments", callerRole);
                assertRowLocked(other, "store_role_assignments", targetRole);
                keyShare(other, "store_role_assignments", historical);
            });
            keyShare(other, "employees", target);
            keyShare(other, "global_role_assignments", callerRole);
            keyShare(other, "store_role_assignments", targetRole);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revalidatesCallerStatusAndManagerRoleAfterContendedLockDespitePreloadedEntities(boolean deactivateCaller) {
        UUID caller = employee(ACTIVE);
        UUID target = employee(ACTIVE);
        UUID admin = employee(ACTIVE);
        UUID store = UUID.randomUUID();
        UUID managerRole = grantStoreRole(caller, store, STORE_MANAGER);
        grantSuperAdmin(admin);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = transaction.execute(status -> {
                if (deactivateCaller) {
                    lockEmployee(caller);
                    jdbc.queryForObject("SELECT id FROM identity_access.employees WHERE id = ? FOR UPDATE", UUID.class, caller);
                } else {
                    guard().requireStoreRoleRevocation(admin, caller, store, managerRole);
                }
                var work = startTransaction(executor, () -> {
                    assertThat(entityManager.find(Employee.class, caller).getAccountStatus()).isEqualTo(ACTIVE);
                    assertThat(entityManager.find(StoreRoleAssignment.class, managerRole).isActive()).isTrue();
                    guard().requireStoreRoleGrant(caller, target, store, SHOP_WORKER);
                    return grantStoreRole(target, store, SHOP_WORKER);
                });
                awaitAdvisoryWait(work);
                if (deactivateCaller) {
                    deactivate(caller);
                } else {
                    revokeStoreRole(managerRole);
                }
                return work;
            });
            assertThatThrownBy(waiter::result).hasCauseInstanceOf(EmployeeAuthorizationException.class)
                    .satisfies(failure -> assertThat(((EmployeeAuthorizationException) failure.getCause()).getCode())
                            .isEqualTo(FORBIDDEN));
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM identity_access.store_role_assignments WHERE employee_id = ?
                """, Long.class, target)).isZero();
    }

    private EmployeeAuthorizationGuard guard() {
        return context.getBean(EmployeeAuthorizationGuard.class);
    }

    private static void assertRowLocked(Connection other, String table, UUID row) {
        SQLException blocked = assertThrows(SQLException.class, () -> keyShareQuery(other, table, row));
        assertThat(blocked.getSQLState()).isEqualTo("55P03");
    }

    private static void keyShare(Connection other, String table, UUID row) {
        try {
            keyShareQuery(other, table, row);
        } catch (SQLException failure) {
            throw new AssertionError("Expected row to be unlocked: " + row, failure);
        }
    }

    private static void keyShareQuery(Connection other, String table, UUID row) throws SQLException {
        try (var statement = other.prepareStatement("SELECT id FROM identity_access." + table + " WHERE id = ? FOR KEY SHARE NOWAIT")) {
            statement.setObject(1, row);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
            }
        }
    }
}
