package com.tirestore.identityaccess.database;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.tirestore.identityaccess.employee.EmployeeAccountStatus;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException;
import com.tirestore.identityaccess.employee.authorization.EmployeeAuthorizationException.Code;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignment;
import com.tirestore.identityaccess.employee.role.GlobalRoleAssignmentRepository;
import com.tirestore.identityaccess.employee.role.StoreRole;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignment;
import com.tirestore.identityaccess.employee.role.StoreRoleAssignmentRepository;

import static com.tirestore.identityaccess.employee.role.GlobalRole.SUPER_ADMIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

abstract class AuthorizationDatabaseTestSupport extends JpaPersistenceTestSupport {

    protected UUID employee(EmployeeAccountStatus status) {
        return employee(UUID.randomUUID(), status);
    }

    protected UUID employee(UUID id, EmployeeAccountStatus status) {
        jdbc.update("""
                INSERT INTO identity_access.employees
                    (id, identity_issuer, identity_subject, email, first_name, last_name, account_status)
                VALUES (?, 'https://employee.example.test', ?, ?, 'Test', 'Employee', ?)
                """, id, id.toString(), id + "@example.test", status.name());
        return id;
    }

    protected UUID grantStoreRole(UUID employee, UUID store, StoreRole role) {
        return context.getBean(StoreRoleAssignmentRepository.class)
                .save(new StoreRoleAssignment(employee, store, role, null)).getId();
    }

    protected UUID grantSuperAdmin(UUID employee) {
        return context.getBean(GlobalRoleAssignmentRepository.class)
                .save(new GlobalRoleAssignment(employee, SUPER_ADMIN, null)).getId();
    }

    protected void revokeStoreRole(UUID assignment) {
        assertThat(jdbc.update("""
                UPDATE identity_access.store_role_assignments SET is_active = FALSE, revoked_at = now() WHERE id = ?
                """, assignment)).isEqualTo(1);
    }

    protected void revokeGlobalRole(UUID assignment) {
        assertThat(jdbc.update("""
                UPDATE identity_access.global_role_assignments SET is_active = FALSE, revoked_at = now() WHERE id = ?
                """, assignment)).isEqualTo(1);
    }

    protected void deactivate(UUID employee) {
        assertThat(jdbc.update("""
                UPDATE identity_access.employees
                SET account_status = 'INACTIVE', lifecycle_version = lifecycle_version + 1, deactivated_at = now()
                WHERE id = ? AND account_status = 'ACTIVE'
                """, employee)).isEqualTo(1);
    }

    protected int backendPid() {
        return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    protected void lockEmployee(UUID id) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", result -> {
        }, "emp-authz:" + id);
    }

    protected boolean tryEmployeeLock(UUID id) {
        return jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))",
                Boolean.class, "emp-authz:" + id);
    }

    protected <T> RunningTransaction<T> startTransaction(Executor executor, Supplier<T> work) {
        var pid = new CompletableFuture<Integer>();
        var outcome = CompletableFuture.supplyAsync(() -> transaction.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout = '8s'");
            jdbc.execute("SET LOCAL statement_timeout = '10s'");
            pid.complete(backendPid());
            return work.get();
        }), executor);
        return new RunningTransaction<>(pid, outcome);
    }

    protected void awaitAdvisoryWait(RunningTransaction<?> waiter) {
        int waitingPid = waiter.pid().orTimeout(5, TimeUnit.SECONDS).join();
        int blockingPid = backendPid();
        assertThat(waitingPid).isNotEqualTo(blockingPid);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline && !waiter.outcome().isDone()) {
            boolean blocked = jdbc.queryForObject("""
                    SELECT ? = ANY(pg_blocking_pids(?))
                      AND EXISTS (SELECT 1 FROM pg_locks WHERE pid = ? AND locktype = 'advisory' AND NOT granted)
                    """, Boolean.class, blockingPid, waitingPid, waitingPid);
            if (blocked) {
                return;
            }
            try {
                Thread.sleep(Duration.ofMillis(15));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while verifying the advisory lock wait", interrupted);
            }
        }
        if (waiter.outcome().isCompletedExceptionally()) {
            waiter.outcome().join();
        }
        throw new AssertionError("PostgreSQL did not report an advisory lock wait between the two transactions");
    }

    protected static void denied(Code code, Runnable work) {
        assertThatThrownBy(work::run).isInstanceOfSatisfying(EmployeeAuthorizationException.class,
                denial -> assertThat(denial.getCode()).isEqualTo(code));
    }

    protected record RunningTransaction<T>(CompletableFuture<Integer> pid, CompletableFuture<T> outcome) {
        T result() {
            return outcome.orTimeout(10, TimeUnit.SECONDS).join();
        }
    }
}
