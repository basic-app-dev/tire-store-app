package com.tirestore.identityaccess.database;

import com.tirestore.identityaccess.IdentityAccessApplication;
import com.tirestore.identityaccess.bootstrap.InitialSuperAdminBootstrapLock;
import com.tirestore.identityaccess.bootstrap.SystemBootstrapState;
import com.tirestore.identityaccess.bootstrap.SystemBootstrapStateRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SystemBootstrapPersistenceTests extends DatabaseTestSupport {

    private static final String ISSUER = "https://identity.example.test/realms/carzoneauto";
    private static final String SUBJECT = "initial-admin-subject";
    private static final String TRY_BOOTSTRAP_LOCK = """
            SELECT pg_try_advisory_xact_lock(hashtextextended('identity-access:initial-super-admin-bootstrap', 0))
            """;

    private ConfigurableApplicationContext context;
    private JdbcTemplate jdbc;
    private SystemBootstrapStateRepository repository;
    private InitialSuperAdminBootstrapLock bootstrapLock;
    private TransactionTemplate transaction;
    private TransactionTemplate independentTransaction;

    @BeforeAll
    void startApplication() {
        context = new SpringApplicationBuilder(IdentityAccessApplication.class)
                .web(WebApplicationType.NONE)
                .registerShutdownHook(false)
                .run(
                        "--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=" + RUNTIME_USER,
                        "--spring.datasource.password=" + RUNTIME_PASSWORD,
                        "--spring.flyway.enabled=true",
                        "--spring.flyway.url=" + jdbcUrl(),
                        "--spring.flyway.user=" + MIGRATOR_USER,
                        "--spring.flyway.password=" + MIGRATOR_PASSWORD);

        jdbc = context.getBean(JdbcTemplate.class);
        repository = context.getBean(SystemBootstrapStateRepository.class);
        bootstrapLock = context.getBean(InitialSuperAdminBootstrapLock.class);
        var transactionManager = context.getBean(PlatformTransactionManager.class);
        transaction = new TransactionTemplate(transactionManager);
        independentTransaction = new TransactionTemplate(transactionManager);
        independentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @AfterAll
    void stopApplication() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void retainsSingletonCompletionEvidenceAfterEmployeeDeactivation() {
        assertTrue(repository.findInitialSuperAdmin().isEmpty());

        assertSqlState("23503", () -> transaction.executeWithoutResult(status ->
                repository.insertInitialSuperAdmin(UUID.randomUUID(), ISSUER, SUBJECT)));

        UUID employeeId = insertEmployee(SUBJECT);
        Instant completedAt = transaction.execute(status -> {
            bootstrapLock.acquire();
            Instant transactionTime = jdbc.queryForObject("SELECT transaction_timestamp()",
                    (result, row) -> result.getTimestamp(1).toInstant());
            var state = repository.insertInitialSuperAdmin(employeeId, ISSUER, SUBJECT);
            assertEquals(transactionTime, state.getCompletedAt());
            return transactionTime;
        });

        assertCompletion(employeeId, completedAt);

        assertEquals(1, jdbc.update("UPDATE identity_access.employees SET account_status = 'INACTIVE' WHERE id = ?",
                employeeId));
        assertSqlState("23503", () -> jdbc.update("DELETE FROM identity_access.employees WHERE id = ?", employeeId));

        String replacementSubject = "replacement-admin-subject";
        UUID replacementId = insertEmployee(replacementSubject);
        assertSqlState("23505", () -> transaction.executeWithoutResult(status -> {
            bootstrapLock.acquire();
            repository.insertInitialSuperAdmin(replacementId, ISSUER, replacementSubject);
        }));

        assertCompletion(employeeId, completedAt);
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM identity_access.system_bootstrap_state", Long.class));
    }

    @Test
    void requiresCallerTransactionForLockAndInsert() {
        assertThrows(IllegalTransactionStateException.class, bootstrapLock::acquire);
        assertThrows(IllegalTransactionStateException.class,
                () -> repository.insertInitialSuperAdmin(UUID.randomUUID(), ISSUER, SUBJECT));
    }

    @ParameterizedTest(name = "rollback holder transaction = {0}")
    @ValueSource(booleans = {false, true})
    void serializesTheCanonicalLockUntilTheHolderTransactionEnds(boolean rollback) throws SQLException {
        transaction.executeWithoutResult(holder -> {
            bootstrapLock.acquire();

            assertEquals(Boolean.FALSE, independentTransaction.execute(contender ->
                    jdbc.queryForObject(TRY_BOOTSTRAP_LOCK, Boolean.class)));

            assertSqlState("55P03", () -> independentTransaction.executeWithoutResult(contender -> {
                jdbc.execute("SET LOCAL lock_timeout = '250ms'");
                bootstrapLock.acquire();
            }));

            if (rollback) {
                holder.setRollbackOnly();
            }
        });

        // A fresh connection detects locks that accidentally survive on the holder's pooled connection.
        try (var observer = runtimeConnection()) {
            observer.setAutoCommit(false);
            assertTrue(queryBoolean(observer, TRY_BOOTSTRAP_LOCK));
            observer.rollback();
        }
    }

    private UUID insertEmployee(String subject) {
        return jdbc.queryForObject("""
                INSERT INTO identity_access.employees
                    (identity_issuer, identity_subject, email, first_name, last_name, account_status)
                VALUES (?, ?, ?, 'Test', 'Employee', 'ACTIVE')
                RETURNING id
                """, UUID.class, ISSUER, subject, subject + "@example.test");
    }

    private void assertCompletion(UUID employeeId, Instant completedAt) {
        var completion = repository.findInitialSuperAdmin().orElseThrow();
        assertEquals(SystemBootstrapState.INITIAL_SUPER_ADMIN, completion.getBootstrapKey());
        assertEquals(employeeId, completion.getBootstrappedEmployeeId());
        assertEquals(ISSUER, completion.getIdentityIssuer());
        assertEquals(SUBJECT, completion.getIdentitySubject());
        assertEquals(completedAt, completion.getCompletedAt());
    }

    private static void assertSqlState(String expected, Runnable operation) {
        var failure = assertThrows(DataAccessException.class, operation::run);
        var sqlException = assertInstanceOf(SQLException.class, failure.getMostSpecificCause());
        assertEquals(expected, sqlException.getSQLState());
    }
}
