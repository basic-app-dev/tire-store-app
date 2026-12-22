package com.tirestore.identityaccess.database;

import com.tirestore.identityaccess.IdentityAccessApplication;
import com.tirestore.identityaccess.lifecycle.EmployeeLifecycleAuditLog;
import com.tirestore.identityaccess.lifecycle.EmployeeLifecycleAuditLogRepository;
import com.tirestore.identityaccess.lifecycle.EmployeeLifecycleSyncTask;
import com.tirestore.identityaccess.lifecycle.EmployeeLifecycleSyncTask.OperationType;
import com.tirestore.identityaccess.lifecycle.EmployeeLifecycleSyncTask.Status;
import com.tirestore.identityaccess.lifecycle.EmployeeLifecycleSyncTaskRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static com.tirestore.identityaccess.lifecycle.EmployeeLifecycleAuditLog.ActorType.EMPLOYEE;
import static com.tirestore.identityaccess.lifecycle.EmployeeLifecycleAuditLog.EventType.DEACTIVATED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmployeeLifecyclePersistenceTests extends DatabaseTestSupport {

    private static final Instant DUE = Instant.parse("2020-01-01T00:00:00Z");
    private static final Instant FUTURE = Instant.parse("2100-01-01T00:00:00Z");

    private ConfigurableApplicationContext context;
    private EmployeeLifecycleSyncTaskRepository tasks;
    private EmployeeLifecycleAuditLogRepository audit;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;

    @BeforeAll
    void startApplication() {
        context = new SpringApplicationBuilder(IdentityAccessApplication.class)
                .web(WebApplicationType.NONE)
                .registerShutdownHook(false)
                .run("--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=" + RUNTIME_USER,
                        "--spring.datasource.password=" + RUNTIME_PASSWORD,
                        "--spring.flyway.enabled=true",
                        "--spring.flyway.url=" + jdbcUrl(),
                        "--spring.flyway.user=" + MIGRATOR_USER,
                        "--spring.flyway.password=" + MIGRATOR_PASSWORD);
        tasks = context.getBean(EmployeeLifecycleSyncTaskRepository.class);
        audit = context.getBean(EmployeeLifecycleAuditLogRepository.class);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @AfterAll
    void stopApplication() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void clearTasks() {
        jdbc.update("DELETE FROM identity_access.employee_lifecycle_sync_tasks");
    }

    @Test
    void insertsAndReloadsTaskWithRetryAndLeaseMetadata() {
        UUID employeeId = insertEmployee();
        UUID operationId = UUID.randomUUID();
        var inserted = tasks.save(new EmployeeLifecycleSyncTask(
                employeeId, operationId, 5_000_000_000L, OperationType.DEACTIVATE_KEYCLOAK, DUE));
        assertNotNull(inserted.getId());
        var initial = findTask(inserted.getId());
        assertEquals(employeeId, initial.getEmployeeId());
        assertEquals(operationId, initial.getOperationId());
        assertEquals(5_000_000_000L, initial.getExpectedLifecycleVersion());
        assertEquals(OperationType.DEACTIVATE_KEYCLOAK, initial.getOperationType());
        assertEquals(Boolean.FALSE, initial.getIntendedKeycloakEnabled());
        assertEquals(Status.PENDING, initial.getStatus());
        assertEquals(0, initial.getAttemptCount());
        assertEquals(0, initial.getTaskVersion());
        assertEquals(DUE, initial.getNextRetryAt());
        assertNotNull(initial.getCreatedAt());
        assertNotNull(initial.getUpdatedAt());

        jdbc.update("""
                UPDATE identity_access.employee_lifecycle_sync_tasks
                SET attempt_count = 2, failure_reason = 'retry', worker_owner = 'worker-a',
                    lease_expires_at = ?, next_retry_at = ?, task_version = 4
                WHERE id = ?
                """, FUTURE.atOffset(ZoneOffset.UTC), FUTURE.atOffset(ZoneOffset.UTC), inserted.getId());
        var retried = findTask(inserted.getId());
        assertEquals(2, retried.getAttemptCount());
        assertEquals("retry", retried.getFailureReason());
        assertEquals("worker-a", retried.getWorkerOwner());
        assertEquals(FUTURE, retried.getLeaseExpiresAt());
        assertEquals(FUTURE, retried.getNextRetryAt());
        assertEquals(4, retried.getTaskVersion());
    }

    @Test
    void enforcesEmployeeReferenceAndUniqueEmployeeOperation() {
        UUID employeeId = insertEmployee();
        UUID operationId = UUID.randomUUID();
        tasks.save(new EmployeeLifecycleSyncTask(employeeId, operationId, 1, OperationType.RESEND_INVITATION, DUE));

        var duplicate = assertThrows(DataIntegrityViolationException.class, () ->
                tasks.save(new EmployeeLifecycleSyncTask(employeeId, operationId, 2,
                        OperationType.REACTIVATE_KEYCLOAK, DUE)));
        assertSqlState("23505", duplicate);
        var missingEmployee = assertThrows(DataIntegrityViolationException.class, () ->
                tasks.save(new EmployeeLifecycleSyncTask(UUID.randomUUID(), UUID.randomUUID(), 1,
                        OperationType.RESEND_INVITATION, DUE)));
        assertSqlState("23503", missingEmployee);
    }

    @Test
    void appendsAuditWithRuntimeRoleAndPreservesActorAttribution() throws SQLException {
        UUID employeeId = insertEmployee();
        UUID actorId = insertEmployee();
        UUID correlationId = UUID.randomUUID();
        var event = new EmployeeLifecycleAuditLog(employeeId, DEACTIVATED, "ACTIVE", "INACTIVE",
                actorId, EMPLOYEE, "requested", correlationId);

        audit.append(event);

        assertNotNull(event.getId());
        var stored = jdbc.queryForMap("""
                SELECT employee_id, event_type, from_status, to_status, actor_employee_id, actor_type,
                       reason, correlation_id, created_at
                FROM identity_access.employee_lifecycle_audit_log
                WHERE id = ?
                """, event.getId());
        assertEquals(employeeId, stored.get("employee_id"));
        assertEquals("DEACTIVATED", stored.get("event_type"));
        assertEquals("ACTIVE", stored.get("from_status"));
        assertEquals("INACTIVE", stored.get("to_status"));
        assertEquals(actorId, stored.get("actor_employee_id"));
        assertEquals("EMPLOYEE", stored.get("actor_type"));
        assertEquals("requested", stored.get("reason"));
        assertEquals(correlationId, stored.get("correlation_id"));
        assertNotNull(stored.get("created_at"));

        try (Connection runtime = runtimeConnection()) {
            assertPermissionDenied(() -> update(runtime, """
                    UPDATE identity_access.employee_lifecycle_audit_log SET reason = 'changed' WHERE id = '%s'
                    """.formatted(event.getId())));
            assertPermissionDenied(() -> update(runtime, """
                    DELETE FROM identity_access.employee_lifecycle_audit_log WHERE id = '%s'
                    """.formatted(event.getId())));
        }
        var referencedActor = assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("DELETE FROM identity_access.employees WHERE id = ?", actorId));
        assertSqlState("23503", referencedActor);
    }

    @Test
    void pollsDuePendingTasksWithAvailableLeasesInRetryOrder() {
        UUID employeeId = insertEmployee();
        UUID expiredLease = insertTask(employeeId, 1, DUE.minusSeconds(60));
        UUID noLease = insertTask(employeeId, 1, DUE);
        UUID activeLease = insertTask(employeeId, 1, DUE.minusSeconds(120));
        UUID completed = insertTask(employeeId, 1, DUE.minusSeconds(180));
        insertTask(employeeId, 1, FUTURE);
        setLease(expiredLease, DUE);
        setLease(activeLease, FUTURE);
        jdbc.update("""
                UPDATE identity_access.employee_lifecycle_sync_tasks SET status = 'COMPLETED' WHERE id = ?
                """, completed);

        assertThrows(IllegalTransactionStateException.class, () -> tasks.lockEligiblePendingTasks(1));
        List<UUID> limited = transaction.execute(status -> pollIds(1));
        assertEquals(List.of(expiredLease), limited);
        List<UUID> eligible = transaction.execute(status -> pollIds(10));
        assertEquals(List.of(expiredLease, noLease), eligible);
    }

    @Test
    void skipsLocksHeldByAnotherOpenTransaction() {
        UUID employeeId = insertEmployee();
        UUID first = insertTask(employeeId, 1, DUE.minusSeconds(60));
        UUID second = insertTask(employeeId, 1, DUE);

        transaction.executeWithoutResult(firstTransaction -> {
            assertEquals(List.of(first), pollIds(1));
            int firstBackend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);

            // REQUIRES_NEW suspends the first transaction without releasing its locks.
            transaction.executeWithoutResult(secondTransaction -> {
                jdbc.execute("SET LOCAL lock_timeout = '2s'");
                int secondBackend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                assertNotEquals(firstBackend, secondBackend);
                assertEquals(List.of(second), pollIds(2));
            });
        });

        assertEquals(List.of(first, second), transaction.execute(status -> pollIds(2)));
    }

    @Test
    void supersedesOnlyOlderPendingTasksAndInvalidatesStaleTaskVersions() {
        UUID employeeId = insertEmployee();
        UUID older = insertTask(employeeId, 1, DUE);
        UUID leased = insertTask(employeeId, 2, DUE);
        UUID sameVersion = insertTask(employeeId, 3, DUE);
        UUID newer = insertTask(employeeId, 4, DUE);
        UUID completed = insertTask(employeeId, 1, DUE);
        UUID unrelated = insertTask(insertEmployee(), 1, DUE);
        setLease(leased, FUTURE);
        jdbc.update("""
                UPDATE identity_access.employee_lifecycle_sync_tasks SET status = 'COMPLETED' WHERE id = ?
                """, completed);
        var stale = findTask(leased);

        transaction.executeWithoutResult(status -> {
            assertEquals(Status.PENDING, findTask(older).getStatus());
            assertEquals(2, tasks.supersedeOlderPendingTasks(employeeId, 3));
            assertEquals(Status.SUPERSEDED, findTask(older).getStatus());
            assertEquals(0, tasks.supersedeOlderPendingTasks(employeeId, 3));
        });

        var superseded = findTask(leased);
        assertEquals(Status.SUPERSEDED, superseded.getStatus());
        assertEquals(stale.getTaskVersion() + 1, superseded.getTaskVersion());
        assertTrue(superseded.getUpdatedAt().isAfter(stale.getUpdatedAt()));
        assertThrows(OptimisticLockingFailureException.class, () -> tasks.save(stale));
        for (UUID untouched : List.of(sameVersion, newer, unrelated)) {
            assertEquals(Status.PENDING, findTask(untouched).getStatus());
            assertEquals(0, findTask(untouched).getTaskVersion());
        }
        assertEquals(Status.COMPLETED, findTask(completed).getStatus());
        assertEquals(0, findTask(completed).getTaskVersion());
    }

    private UUID insertEmployee() {
        UUID identity = UUID.randomUUID();
        return jdbc.queryForObject("""
                INSERT INTO identity_access.employees (identity_issuer, identity_subject, email, first_name, last_name)
                VALUES ('https://identity.example.test', ?, ?, 'Test', 'Employee')
                RETURNING id
                """, UUID.class, identity.toString(), identity + "@example.test");
    }

    private UUID insertTask(UUID employeeId, long lifecycleVersion, Instant retryAt) {
        return tasks.save(new EmployeeLifecycleSyncTask(
                employeeId, UUID.randomUUID(), lifecycleVersion, OperationType.RESEND_INVITATION, retryAt)).getId();
    }

    private void setLease(UUID id, Instant expiry) {
        OffsetDateTime leaseExpiresAt = expiry.atOffset(ZoneOffset.UTC);
        jdbc.update("""
                UPDATE identity_access.employee_lifecycle_sync_tasks
                SET worker_owner = 'existing-worker', lease_expires_at = ?, task_version = task_version + 1
                WHERE id = ?
                """, leaseExpiresAt, id);
    }

    private EmployeeLifecycleSyncTask findTask(UUID id) {
        return tasks.findById(id).orElseThrow();
    }

    private List<UUID> pollIds(int batchSize) {
        return tasks.lockEligiblePendingTasks(batchSize).stream().map(EmployeeLifecycleSyncTask::getId).toList();
    }

    private static void assertSqlState(String expected, DataIntegrityViolationException exception) {
        var cause = (SQLException) exception.getMostSpecificCause();
        assertEquals(expected, cause.getSQLState());
    }
}
