package com.tirestore.identityaccess.database;

import com.tirestore.identityaccess.IdentityAccessApplication;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningAttempt;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningAttemptRepository;
import com.tirestore.identityaccess.provisioning.EmployeeProvisioningAttemptStatus;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static com.tirestore.identityaccess.provisioning.EmployeeProvisioningAttemptStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmployeeProvisioningAttemptRepositoryTests extends DatabaseTestSupport {

    private static final String REQUEST_HASH = "a".repeat(64);
    private static final Instant CREATED_AT = Instant.parse("2025-01-01T12:34:56.123456Z");
    private static final Instant EXPIRES_AT = CREATED_AT.plus(Duration.ofDays(90));

    private ConfigurableApplicationContext context;
    private EmployeeProvisioningAttemptRepository repository;
    private JdbcTemplate jdbc;
    private TransactionTemplate writeTransaction;
    private UUID requester;
    private UUID otherRequester;

    @BeforeAll
    void startPersistenceContext() {
        context = new SpringApplicationBuilder(IdentityAccessApplication.class)
                .web(WebApplicationType.NONE)
                .registerShutdownHook(false)
                .initializers(application -> {
                    var sources = application.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .run(
                        "--spring.flyway.enabled=true",
                        "--IDENTITY_ACCESS_DB_URL=" + jdbcUrl(),
                        "--IDENTITY_ACCESS_DB_USERNAME=" + RUNTIME_USER,
                        "--IDENTITY_ACCESS_APP_PASSWORD=" + RUNTIME_PASSWORD,
                        "--IDENTITY_ACCESS_MIGRATOR_USERNAME=" + MIGRATOR_USER,
                        "--IDENTITY_ACCESS_MIGRATOR_PASSWORD=" + MIGRATOR_PASSWORD
                );

        repository = context.getBean(EmployeeProvisioningAttemptRepository.class);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        writeTransaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        requester = insertEmployee();
        otherRequester = insertEmployee();
    }

    @AfterAll
    void closePersistenceContext() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void deletePreviousAttempts() {
        jdbc.update("DELETE FROM identity_access.employee_provisioning_attempts");
    }

    @Test
    void roundTripsAllTwentyFiveColumnsAgainstValidatedSchema() {
        var original = new EmployeeProvisioningAttempt(
                requester, UUID.randomUUID(), REQUEST_HASH, testEmail(), "Test", "Employee",
                "+15555550123", "EMP-123", "shop_worker", UUID.randomUUID(), EXPIRES_AT, CREATED_AT);
        UUID correlationId = original.getKeycloakProvisioningCorrelationId();
        ReflectionTestUtils.setField(original, "keycloakIssuer", "https://identity.example.test/" + "a".repeat(300));
        ReflectionTestUtils.setField(original, "keycloakSubject", "b".repeat(400));
        ReflectionTestUtils.setField(original, "employeeId", otherRequester);
        ReflectionTestUtils.setField(original, "status", KEYCLOAK_CREATED);
        ReflectionTestUtils.setField(original, "attemptCount", 3);
        ReflectionTestUtils.setField(original, "nextRetryAt", CREATED_AT.plusSeconds(30));
        ReflectionTestUtils.setField(original, "failureReason", "transient test failure");
        ReflectionTestUtils.setField(original, "workerOwner", "worker-a");
        ReflectionTestUtils.setField(original, "leaseExpiresAt", CREATED_AT.plusSeconds(60));
        ReflectionTestUtils.setField(original, "attemptVersion", 7);
        ReflectionTestUtils.setField(original, "updatedAt", CREATED_AT.plusSeconds(1));

        assertThat(original.getId()).isNull();
        UUID id = insert(original).getId();
        var loaded = reload(original);

        assertThat(id).isNotNull();
        assertThat(loaded).isNotSameAs(original);
        assertThat(loaded.getKeycloakProvisioningCorrelationId()).isEqualTo(correlationId);
        assertThat(loaded).usingRecursiveComparison().isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo(RUNTIME_USER);
        assertThat(context.getBean(EntityManagerFactory.class).getProperties())
                .containsEntry("hibernate.hbm2ddl.auto", "validate");
    }

    @Test
    void roundTripsNullableFieldsAndInitialValues() {
        var original = newAttempt(requester, UUID.randomUUID(), testEmail(), CREATED_AT);
        var loaded = reload(insert(original));

        assertThat(loaded).usingRecursiveComparison().isEqualTo(original);
        assertThat(loaded.getStatus()).isEqualTo(PENDING);
        assertThat(loaded.getAttemptCount()).isZero();
        assertThat(loaded.getAttemptVersion()).isZero();
        assertThat(loaded.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(loaded.getUpdatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void ormUpdatesPreserveRequestIdentityHashAndCorrelationId() {
        var original = insertAttempt(requester, UUID.randomUUID(), testEmail(), PENDING);
        writeTransaction.executeWithoutResult(transaction -> {
            var managed = reload(original);
            ReflectionTestUtils.setField(managed, "requestingEmployeeId", otherRequester);
            ReflectionTestUtils.setField(managed, "idempotencyKey", UUID.randomUUID());
            ReflectionTestUtils.setField(managed, "requestHash", "b".repeat(64));
            ReflectionTestUtils.setField(managed, "keycloakProvisioningCorrelationId", UUID.randomUUID());
            ReflectionTestUtils.setField(managed, "targetFirstName", "Changed");
        });

        var loaded = reload(original);
        assertThat(loaded.getTargetFirstName()).isEqualTo("Changed");
        assertThat(loaded.getRequestingEmployeeId()).isEqualTo(original.getRequestingEmployeeId());
        assertThat(loaded.getIdempotencyKey()).isEqualTo(original.getIdempotencyKey());
        assertThat(loaded.getRequestHash()).isEqualTo(REQUEST_HASH);
        assertThat(loaded.getKeycloakProvisioningCorrelationId())
                .isEqualTo(original.getKeycloakProvisioningCorrelationId());
    }

    @Test
    void publicRepositoryExposesOnlyInsertAndRequiredQueries() {
        assertThat(EmployeeProvisioningAttemptRepository.class.getMethods())
                .extracting(Method::getName)
                .containsExactlyInAnyOrder("insert", "findByRequestingEmployeeIdAndIdempotencyKey",
                        "findActiveByTargetEmail", "lockRecoverableAttempts");
    }

    @Test
    void insertRequiresAnExistingWriteTransaction() {
        var attempt = newAttempt(requester, UUID.randomUUID(), testEmail(), CREATED_AT);
        assertThatThrownBy(() -> repository.insert(attempt))
                .isInstanceOf(IllegalTransactionStateException.class);

        var readOnlyTransaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        readOnlyTransaction.setReadOnly(true);
        assertThatThrownBy(() -> readOnlyTransaction.executeWithoutResult(transaction -> repository.insert(attempt)))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("caller-owned JPA write transaction");
        assertThat(attempt.getId()).isNull();
        assertThat(repository.findByRequestingEmployeeIdAndIdempotencyKey(requester, attempt.getIdempotencyKey()))
                .isEmpty();
    }

    @Test
    void detachedAttemptCannotOverwriteACommittedClaimThroughInsert() {
        var original = newAttempt(requester, UUID.randomUUID(), testEmail(), CREATED_AT);
        var stale = writeTransaction.execute(transaction -> {
            repository.insert(original);
            return reload(original);
        });
        assertThat(stale.getId()).isNotNull();
        assertThat(stale.getAttemptVersion()).isZero();
        assertThat(stale.getWorkerOwner()).isNull();

        Instant leaseExpiresAt = databaseTime().plusSeconds(30);
        writeTransaction.executeWithoutResult(transaction -> claimForTest(stale.getId(), leaseExpiresAt));

        assertThatThrownBy(() -> insert(stale))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("Attempt already has an ID");

        var claimed = writeTransaction.execute(transaction -> reload(stale));
        assertClaim(claimed, leaseExpiresAt);
    }

    @Test
    @Timeout(20)
    void dirtyCheckingPreservesWorkflowFieldsAfterAConcurrentClaim() {
        var original = insertAttempt(requester, UUID.randomUUID(), testEmail(), PENDING);
        Instant leaseExpiresAt = databaseTime().plusSeconds(30);
        var claimTransaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        claimTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        writeTransaction.executeWithoutResult(transaction -> {
            var managed = reload(original);
            assertThat(managed.getAttemptVersion()).isZero();
            Integer readerBackend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            claimTransaction.executeWithoutResult(claim -> {
                assertThat(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class)).isNotEqualTo(readerBackend);
                claimForTest(managed.getId(), leaseExpiresAt);
            });

            ReflectionTestUtils.setField(managed, "workerOwner", "stale-worker");
            ReflectionTestUtils.setField(managed, "leaseExpiresAt", CREATED_AT);
            ReflectionTestUtils.setField(managed, "attemptVersion", 99);
            ReflectionTestUtils.setField(managed, "status", FAILED);
            ReflectionTestUtils.setField(managed, "updatedAt", CREATED_AT);
            // Force an ORM UPDATE while the managed entity still has a stale workflow snapshot.
            ReflectionTestUtils.setField(managed, "targetFirstName", "Changed");
        });

        var claimed = writeTransaction.execute(transaction -> reload(original));
        assertThat(claimed.getTargetFirstName()).isEqualTo("Changed");
        assertClaim(claimed, leaseExpiresAt);
    }

    @ParameterizedTest
    @EnumSource(EmployeeProvisioningAttemptStatus.class)
    void persistsCanonicalStatusAndFiltersActiveEmailLookup(EmployeeProvisioningAttemptStatus status) {
        String localPart = UUID.randomUUID().toString();
        var attempt = insertAttempt(requester, UUID.randomUUID(), localPart + "@Example.Test", status);

        assertThat(jdbc.queryForObject("""
                SELECT status FROM identity_access.employee_provisioning_attempts WHERE id = ?
                """, String.class, attempt.getId())).isEqualTo(status.name());
        assertThat(repository.findByRequestingEmployeeIdAndIdempotencyKey(requester, attempt.getIdempotencyKey()))
                .hasValueSatisfying(found -> assertThat(found.getStatus()).isEqualTo(status));
        var active = repository.findActiveByTargetEmail(localPart + "@example.TEST");
        switch (status) {
            case PENDING, KEYCLOAK_CREATED, EMPLOYEE_PERSISTED, COMPENSATING ->
                    assertThat(active).hasValueSatisfying(found -> assertThat(found.getId()).isEqualTo(attempt.getId()));
            case COMPLETED, REJECTED, FAILED -> assertThat(active).isEmpty();
        }
    }

    @Test
    void idempotencyIsRequesterScopedAndIncludesTerminalAttempts() {
        UUID key = UUID.randomUUID();
        var first = insertAttempt(requester, key, testEmail(), COMPLETED);
        var second = insertAttempt(otherRequester, key, testEmail(), PENDING);

        assertThat(repository.findByRequestingEmployeeIdAndIdempotencyKey(requester, key))
                .hasValueSatisfying(found -> assertThat(found.getId()).isEqualTo(first.getId()));
        assertThat(repository.findByRequestingEmployeeIdAndIdempotencyKey(otherRequester, key))
                .hasValueSatisfying(found -> assertThat(found.getId()).isEqualTo(second.getId()));
        assertThat(repository.findByRequestingEmployeeIdAndIdempotencyKey(UUID.randomUUID(), key)).isEmpty();
        assertThat(repository.findByRequestingEmployeeIdAndIdempotencyKey(requester, UUID.randomUUID())).isEmpty();

        assertThatThrownBy(() -> insertAttempt(requester, key, testEmail(), FAILED))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_emp_provisioning_idempotency");
    }

    @Test
    void databaseEnforcesCaseInsensitiveUniquenessForActiveAttempts() {
        String localPart = UUID.randomUUID().toString();
        insertAttempt(requester, UUID.randomUUID(), localPart + "@Example.Test", COMPLETED);
        var active = insertAttempt(otherRequester, UUID.randomUUID(), localPart + "@example.test", COMPENSATING);

        assertThat(repository.findActiveByTargetEmail(localPart + "@Example.Test"))
                .hasValueSatisfying(found -> assertThat(found.getId()).isEqualTo(active.getId()));
        assertThatThrownBy(() -> insertAttempt(requester, UUID.randomUUID(), localPart + "@EXAMPLE.TEST", PENDING))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_active_provisioning_email");
    }

    @Test
    void databaseEnforcesEmployeeReferences() {
        assertThatThrownBy(() -> insertAttempt(UUID.randomUUID(), UUID.randomUUID(), testEmail(), PENDING))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("employee_provisioning_attempts_requesting_employee_id_fkey");

        var attempt = newAttempt(requester, UUID.randomUUID(), testEmail(), CREATED_AT);
        ReflectionTestUtils.setField(attempt, "employeeId", UUID.randomUUID());
        assertThatThrownBy(() -> insert(attempt))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("employee_provisioning_attempts_employee_id_fkey");
    }

    @Test
    void pollsOnlyEligibleActiveAttempts() {
        Instant now = databaseTime();
        Instant past = now.minusSeconds(60);
        Instant future = now.plusSeconds(600);

        UUID dueUnowned = recoveryAttempt(PENDING, past, null, null, CREATED_AT);
        UUID dueExpired = recoveryAttempt(KEYCLOAK_CREATED, past, "worker", past, CREATED_AT);
        UUID unscheduledExpired = recoveryAttempt(EMPLOYEE_PERSISTED, null, "worker", past, CREATED_AT);
        UUID dueCompensating = recoveryAttempt(COMPENSATING, past, null, null, CREATED_AT);
        recoveryAttempt(PENDING, future, null, null, CREATED_AT);
        recoveryAttempt(PENDING, future, "worker", past, CREATED_AT);
        recoveryAttempt(PENDING, past, "worker", future, CREATED_AT);
        recoveryAttempt(PENDING, null, "worker", future, CREATED_AT);
        recoveryAttempt(PENDING, null, null, null, CREATED_AT);
        recoveryAttempt(PENDING, past, "worker", null, CREATED_AT);
        recoveryAttempt(PENDING, null, "worker", null, CREATED_AT);
        recoveryAttempt(PENDING, past, null, past, CREATED_AT);
        recoveryAttempt(PENDING, null, null, past, CREATED_AT);
        for (var status : List.of(COMPLETED, REJECTED, FAILED)) {
            recoveryAttempt(status, past, "worker", past, CREATED_AT);
        }

        assertThat(EXPIRES_AT).isBefore(now);
        assertThat(pollInWriteTransaction(100))
                .containsExactlyInAnyOrder(dueUnowned, dueExpired, unscheduledExpired, dueCompensating);
    }

    @Test
    void appliesBatchLimitAndDeterministicOrdering() {
        Instant retry = databaseTime().minusSeconds(120);
        UUID first = recoveryAttempt(PENDING, null, "worker", retry.minusSeconds(1), CREATED_AT);
        UUID tieA = recoveryAttempt(PENDING, retry, null, null, CREATED_AT);
        UUID tieB = recoveryAttempt(PENDING, retry.minusSeconds(2), "worker", retry, CREATED_AT);
        UUID laterCreation = recoveryAttempt(PENDING, retry, null, null, CREATED_AT.plusSeconds(1));
        UUID laterEligibility = recoveryAttempt(PENDING, retry, "worker", retry.plusSeconds(1), CREATED_AT);

        var ties = List.of(tieA, tieB).stream().sorted(Comparator.comparing(UUID::toString)).toList();
        assertThat(pollInWriteTransaction(2)).containsExactly(first, ties.getFirst());
        assertThat(pollInWriteTransaction(10))
                .containsExactly(first, ties.getFirst(), ties.getLast(), laterCreation, laterEligibility);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void rejectsNonPositiveLimits(int limit) {
        assertThatThrownBy(() -> pollInWriteTransaction(limit))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasMessageContaining("batchSize must be positive");
    }

    @Test
    void pollingRequiresAnExistingWriteTransaction() {
        assertThatThrownBy(() -> repository.lockRecoverableAttempts(1))
                .isInstanceOf(IllegalTransactionStateException.class);

        var readOnlyTransaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        readOnlyTransaction.setReadOnly(true);
        assertThatThrownBy(() -> readOnlyTransaction.execute(transaction -> pollIds(1)))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("caller-owned JPA write transaction");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(20)
    void skipsAnOverlappingPhysicalTransactionAndReleasesLocks(boolean rollback) {
        Instant retry = databaseTime().minusSeconds(60);
        UUID first = recoveryAttempt(PENDING, retry, null, null, CREATED_AT);
        UUID second = recoveryAttempt(PENDING, retry.plusSeconds(1), null, null, CREATED_AT);

        var contender = Executors.newSingleThreadExecutor();
        try {
            writeTransaction.executeWithoutResult(transactionA -> {
                jdbc.execute("SET LOCAL statement_timeout = '3s'");
                Integer backendA = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                assertThat(pollIds(1)).containsExactly(first);

                var otherPoll = contender.submit(() -> writeTransaction.execute(transactionB -> {
                    jdbc.execute("SET LOCAL statement_timeout = '3s'");
                    Integer backendB = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    return new PollResult(backendB, pollIds(2));
                }));
                assertThat(otherPoll).succeedsWithin(Duration.ofSeconds(5)).satisfies(result -> {
                    assertThat(result.backend()).isNotEqualTo(backendA);
                    assertThat(result.attempts()).containsExactly(second);
                });

                if (rollback) {
                    transactionA.setRollbackOnly();
                }
            });

            assertThat(pollInWriteTransaction(2)).containsExactly(first, second);
        } finally {
            contender.shutdownNow();
        }
    }

    private UUID insertEmployee() {
        return jdbc.queryForObject("""
                INSERT INTO identity_access.employees (identity_issuer, identity_subject, email, first_name, last_name)
                VALUES ('https://identity.example.test', ?, ?, 'Test', 'Requester')
                RETURNING id
                """, UUID.class, UUID.randomUUID().toString(), testEmail());
    }

    private EmployeeProvisioningAttempt insertAttempt(UUID employee, UUID key, String email,
            EmployeeProvisioningAttemptStatus status) {
        var attempt = newAttempt(employee, key, email, CREATED_AT);
        ReflectionTestUtils.setField(attempt, "status", status);
        return insert(attempt);
    }

    private UUID recoveryAttempt(EmployeeProvisioningAttemptStatus status, Instant nextRetryAt,
            String owner, Instant leaseExpiresAt, Instant createdAt) {
        var attempt = newAttempt(requester, UUID.randomUUID(), testEmail(), createdAt);
        ReflectionTestUtils.setField(attempt, "status", status);
        ReflectionTestUtils.setField(attempt, "nextRetryAt", nextRetryAt);
        ReflectionTestUtils.setField(attempt, "workerOwner", owner);
        ReflectionTestUtils.setField(attempt, "leaseExpiresAt", leaseExpiresAt);
        return insert(attempt).getId();
    }

    private EmployeeProvisioningAttempt insert(EmployeeProvisioningAttempt attempt) {
        writeTransaction.executeWithoutResult(transaction -> repository.insert(attempt));
        return attempt;
    }

    private EmployeeProvisioningAttempt reload(EmployeeProvisioningAttempt attempt) {
        return repository.findByRequestingEmployeeIdAndIdempotencyKey(
                attempt.getRequestingEmployeeId(), attempt.getIdempotencyKey()).orElseThrow();
    }

    private void claimForTest(UUID id, Instant leaseExpiresAt) {
        jdbc.execute("SET LOCAL statement_timeout = '3s'");
        int updated = jdbc.update("""
                UPDATE identity_access.employee_provisioning_attempts
                SET worker_owner = 'current-worker', lease_expires_at = ?,
                    attempt_version = attempt_version + 1, updated_at = statement_timestamp()
                WHERE id = ? AND attempt_version = 0 AND worker_owner IS NULL AND lease_expires_at IS NULL
                """, leaseExpiresAt.atOffset(ZoneOffset.UTC), id);
        assertThat(updated).isOne();
    }

    private static void assertClaim(EmployeeProvisioningAttempt claimed, Instant leaseExpiresAt) {
        assertThat(claimed.getWorkerOwner()).isEqualTo("current-worker");
        assertThat(claimed.getLeaseExpiresAt()).isEqualTo(leaseExpiresAt);
        assertThat(claimed.getAttemptVersion()).isOne();
        assertThat(claimed.getStatus()).isEqualTo(PENDING);
        assertThat(claimed.getUpdatedAt()).isAfter(CREATED_AT);
    }

    private static EmployeeProvisioningAttempt newAttempt(UUID employee, UUID key, String email, Instant createdAt) {
        return new EmployeeProvisioningAttempt(employee, key, REQUEST_HASH, email, "Test", "Employee",
                null, null, "super_admin", null, EXPIRES_AT, createdAt);
    }

    private Instant databaseTime() {
        return jdbc.queryForObject("SELECT statement_timestamp()",
                (row, number) -> row.getObject(1, OffsetDateTime.class).toInstant());
    }

    private List<UUID> pollInWriteTransaction(int limit) {
        return writeTransaction.execute(transaction -> pollIds(limit));
    }

    private List<UUID> pollIds(int limit) {
        return repository.lockRecoverableAttempts(limit).stream().map(EmployeeProvisioningAttempt::getId).toList();
    }

    private static String testEmail() {
        return UUID.randomUUID() + "@example.test";
    }

    private record PollResult(Integer backend, List<UUID> attempts) {
    }
}
