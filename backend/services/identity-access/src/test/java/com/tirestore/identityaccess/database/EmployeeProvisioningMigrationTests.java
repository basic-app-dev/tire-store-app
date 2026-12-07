package com.tirestore.identityaccess.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.tirestore.identityaccess.database.DatabaseTestSupport.APPLICATION_SCHEMA;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATION_SCHEMA;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATOR_PASSWORD;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATOR_USER;
import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class EmployeeProvisioningMigrationTests {

    private static final String TABLE = "identity_access.employee_provisioning_attempts";
    private static final String HISTORY = "flyway_metadata.flyway_schema_history";
    private static final String IDEMPOTENCY_CONSTRAINT = "uq_emp_provisioning_idempotency";
    private static final String ACTIVE_EMAIL_INDEX = "uq_active_provisioning_email";
    private static final List<String> ROLES = List.of("shop_worker", "store_manager", "super_admin");
    private static final List<String> ACTIVE_STATUSES = List.of(
            "PENDING", "KEYCLOAK_CREATED", "EMPLOYEE_PERSISTED", "COMPENSATING"
    );

    @Nested
    class CleanDatabase extends DatabaseTestSupport {

        @BeforeAll
        void migrateDatabase() {
            Flyway flyway = migrationConfiguration(jdbcUrl()).target("3").load();
            assertEquals(3, flyway.migrate().migrationsExecuted);
            flyway.validate();
        }

        @Test
        void matchesCanonicalColumnsConstraintsIndexesAndOwnership() throws SQLException {
            try (Connection connection = migratorConnection()) {
                execute(connection, "SET search_path TO pg_catalog");

                assertEquals(List.of(
                        "id|uuid|true|gen_random_uuid()",
                        "requesting_employee_id|uuid|true|",
                        "idempotency_key|uuid|true|",
                        "request_hash|character varying(64)|true|",
                        "target_email|character varying(255)|true|",
                        "target_first_name|character varying(100)|true|",
                        "target_last_name|character varying(100)|true|",
                        "target_phone_number|character varying(32)|false|",
                        "target_employee_code|character varying(64)|false|",
                        "requested_role_name|character varying(32)|true|",
                        "requested_store_id|uuid|false|",
                        "keycloak_issuer|text|false|",
                        "keycloak_subject|text|false|",
                        "keycloak_provisioning_correlation_id|uuid|true|gen_random_uuid()",
                        "employee_id|uuid|false|",
                        "status|character varying(32)|true|",
                        "attempt_count|integer|true|0",
                        "next_retry_at|timestamp with time zone|false|",
                        "failure_reason|character varying(256)|false|",
                        "worker_owner|character varying(128)|false|",
                        "lease_expires_at|timestamp with time zone|false|",
                        "attempt_version|integer|true|0",
                        "expires_at|timestamp with time zone|true|",
                        "created_at|timestamp with time zone|true|now()",
                        "updated_at|timestamp with time zone|true|now()"
                ), queryRows(connection, """
                        SELECT concat_ws('|', a.attname, format_type(a.atttypid, a.atttypmod),
                                         a.attnotnull::text, coalesce(pg_get_expr(d.adbin, d.adrelid), ''))
                        FROM pg_attribute a
                        LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                        WHERE a.attrelid = '%s'::regclass AND a.attnum > 0 AND NOT a.attisdropped
                        ORDER BY a.attnum
                        """.formatted(TABLE)));

                assertEquals(List.of(
                        "CHECK (" + enumExpression("requested_role_name", ROLES) + ")",
                        "CHECK (" + enumExpression("status", List.of("PENDING", "KEYCLOAK_CREATED",
                                "EMPLOYEE_PERSISTED", "COMPLETED", "COMPENSATING", "REJECTED", "FAILED")) + ")",
                        "FOREIGN KEY (employee_id) REFERENCES identity_access.employees(id) ON DELETE SET NULL",
                        "FOREIGN KEY (requesting_employee_id) REFERENCES identity_access.employees(id) ON DELETE RESTRICT",
                        "PRIMARY KEY (id)",
                        "UNIQUE (requesting_employee_id, idempotency_key)"
                ), queryRows(connection, """
                        SELECT pg_get_constraintdef(oid, true)
                        FROM pg_constraint
                        WHERE conrelid = '%s'::regclass
                        ORDER BY 1
                        """.formatted(TABLE)));

                String activePredicate = enumExpression("status", ACTIVE_STATUSES);
                assertEquals(List.of(
                        "employee_provisioning_attempts_pkey|true|btree|id|",
                        "idx_provisioning_recovery_poll|false|btree|status,next_retry_at,lease_expires_at|"
                                + activePredicate,
                        "uq_active_provisioning_email|true|btree|lower(target_email::text)|" + activePredicate,
                        "uq_emp_provisioning_idempotency|true|btree|requesting_employee_id,idempotency_key|"
                ), queryRows(connection, """
                        SELECT concat_ws('|', c.relname, i.indisunique::text, access_method.amname,
                                         (SELECT string_agg(pg_get_indexdef(i.indexrelid, pos, true), ',' ORDER BY pos)
                                          FROM generate_series(1, i.indnatts::integer) AS pos),
                                         coalesce(pg_get_expr(i.indpred, i.indrelid, true), ''))
                        FROM pg_index i
                        JOIN pg_class c ON c.oid = i.indexrelid
                        JOIN pg_am access_method ON access_method.oid = c.relam
                        WHERE i.indrelid = '%s'::regclass
                        ORDER BY c.relname
                        """.formatted(TABLE)));

                assertEquals(MIGRATOR_USER, queryString(connection, """
                        SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = '%s'::regclass
                        """.formatted(TABLE)));
            }
        }

        @Test
        void enforcesIdempotencyWithinOneRequesterAcrossStatuses() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID firstRequester = insertEmployee(this, connection);
                UUID secondRequester = insertEmployee(this, connection);
                UUID key = UUID.randomUUID();

                insertAttempt(connection, firstRequester, key, testEmail(), "shop_worker", "COMPLETED");
                assertConstraintViolation(IDEMPOTENCY_CONSTRAINT,
                        () -> insertAttempt(connection, firstRequester, key, testEmail(), "shop_worker", "PENDING"));
                insertAttempt(connection, secondRequester, key, testEmail(), "shop_worker", "PENDING");

                assertEquals(2, queryLong(connection,
                        "SELECT count(*) FROM %s WHERE idempotency_key = '%s'".formatted(TABLE, key)));
            }
        }

        @Test
        void enforcesCaseInsensitiveEmailUniquenessOnlyForActiveStatuses() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID requester = insertEmployee(this, connection);
                String email = testEmail();
                String uppercaseEmail = email.toUpperCase(Locale.ROOT);
                insertAttempt(connection, requester, UUID.randomUUID(), email, "shop_worker", "COMPLETED");
                insertAttempt(connection, requester, UUID.randomUUID(), uppercaseEmail, "store_manager", "REJECTED");
                insertAttempt(connection, requester, UUID.randomUUID(), email, "super_admin", "FAILED");

                UUID activeAttempt = insertAttempt(connection, requester, UUID.randomUUID(), email,
                        "shop_worker", "PENDING");
                for (String status : ACTIVE_STATUSES) {
                    assertEquals(1, update(connection, "UPDATE %s SET status = '%s' WHERE id = '%s'"
                            .formatted(TABLE, status, activeAttempt)));
                    assertConstraintViolation(ACTIVE_EMAIL_INDEX, () -> insertAttempt(connection, requester,
                            UUID.randomUUID(), uppercaseEmail, "store_manager", "PENDING"));
                }

                assertEquals(4, queryLong(connection,
                        "SELECT count(*) FROM %s WHERE lower(target_email) = '%s'".formatted(TABLE, email)));
                assertSqlState("23514", () -> insertAttempt(connection, requester, UUID.randomUUID(),
                        testEmail(), "customer", "PENDING"));
                assertSqlState("23514", () -> insertAttempt(connection, requester, UUID.randomUUID(),
                        testEmail(), "shop_worker", "UNKNOWN"));
            }
        }

        @Test
        void concurrentSameEmailAttemptsProduceOneCommitAndOneUniqueViolation() throws Exception {
            try (Connection winner = runtimeConnection(); Connection observer = runtimeConnection()) {
                UUID firstRequester = insertEmployee(this, observer);
                UUID secondRequester = insertEmployee(this, observer);
                String email = testEmail();
                winner.setAutoCommit(false);

                ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
                try {
                    long winnerPid = queryLong(winner, "SELECT pg_backend_pid()");
                    insertAttempt(winner, firstRequester, UUID.randomUUID(), email, "shop_worker", "PENDING");
                    CompletableFuture<Long> contenderPid = new CompletableFuture<>();
                    Future<SQLException> contender = worker.submit(() -> competeForEmail(
                            secondRequester, email.toUpperCase(Locale.ROOT), contenderPid
                    ));

                    long blockedPid = contenderPid.get(5, TimeUnit.SECONDS);
                    awaitDatabaseBlock(observer, blockedPid, winnerPid);
                    winner.commit();

                    SQLException rejected = contender.get(10, TimeUnit.SECONDS);
                    assertNotNull(rejected, "The competing transaction must fail");
                    assertUniqueViolation(ACTIVE_EMAIL_INDEX, rejected);
                    assertEquals(1, queryLong(observer, """
                            SELECT count(*) FROM %s WHERE lower(target_email) = '%s' AND status = 'PENDING'
                            """.formatted(TABLE, email)));
                    assertEquals(firstRequester.toString(), queryString(observer, """
                            SELECT requesting_employee_id FROM %s WHERE lower(target_email) = '%s'
                            """.formatted(TABLE, email)));
                } finally {
                    try {
                        winner.rollback();
                    } finally {
                        worker.shutdownNow();
                        assertTrue(worker.awaitTermination(15, TimeUnit.SECONDS), "The database worker must terminate");
                    }
                }
            }
        }

        @Test
        void employeeReferencesRejectMissingRowsAndApplyCanonicalDeleteActions() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID requester = insertEmployee(this, connection);
                UUID employee = insertEmployee(this, connection);
                UUID missing = UUID.randomUUID();
                assertSqlState("23503", () -> insertAttempt(connection, missing, UUID.randomUUID(),
                        testEmail(), "shop_worker", "PENDING"));

                UUID attempt = insertAttempt(connection, requester, UUID.randomUUID(),
                        testEmail(), "shop_worker", "PENDING");
                String associateEmployee = "UPDATE %s SET employee_id = '%s' WHERE id = '%s'";
                assertSqlState("23503", () -> update(connection, associateEmployee.formatted(TABLE, missing, attempt)));
                assertEquals(1, update(connection, associateEmployee.formatted(TABLE, employee, attempt)));

                String deleteEmployee = "DELETE FROM identity_access.employees WHERE id = '%s'";
                assertSqlState("23503", () -> update(connection, deleteEmployee.formatted(requester)));
                assertEquals(1, update(connection, deleteEmployee.formatted(employee)));
                assertNull(queryString(connection,
                        "SELECT employee_id FROM %s WHERE id = '%s'".formatted(TABLE, attempt)));
            }
        }

        @Test
        void runtimeCanUseDmlAndCannotChangeSchemaOrFlywayHistory() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                assertEquals(RUNTIME_USER, queryString(connection, "SELECT current_user"));
                UUID requester = insertEmployee(this, connection);
                UUID attempt = insertAttempt(connection, requester, UUID.randomUUID(),
                        testEmail(), "shop_worker", "PENDING");
                String row = " WHERE id = '%s'".formatted(attempt);

                assertEquals("PENDING", queryString(connection, "SELECT status FROM " + TABLE + row));
                assertSqlState("23502", () -> update(connection, "UPDATE " + TABLE + " SET expires_at = NULL" + row));
                assertEquals(1, update(connection, "UPDATE " + TABLE + " SET status = 'COMPLETED'" + row));
                assertEquals(1, update(connection, "DELETE FROM " + TABLE + row));

                assertPermissionDenied(() -> execute(connection,
                        "CREATE TABLE identity_access.employee_provisioning_privilege_probe (id integer)"));
                assertPermissionDenied(() -> execute(connection, "ALTER TABLE " + TABLE + " ADD COLUMN forbidden text"));
                assertPermissionDenied(() -> execute(connection, "DROP TABLE " + TABLE));
                assertPermissionDenied(() -> execute(connection, "TRUNCATE TABLE " + TABLE));
                assertPermissionDenied(() -> queryLong(connection, "SELECT count(*) FROM " + HISTORY));
                assertPermissionDenied(() -> execute(connection, "UPDATE " + HISTORY + " SET success = false"));
            }
        }

        private SQLException competeForEmail(UUID requester, String email, CompletableFuture<Long> backendPid)
                throws SQLException {
            try (Connection contender = runtimeConnection()) {
                contender.setAutoCommit(false);
                execute(contender, "SET LOCAL lock_timeout = '10s'");
                execute(contender, "SET LOCAL statement_timeout = '12s'");
                backendPid.complete(queryLong(contender, "SELECT pg_backend_pid()"));

                try {
                    insertAttempt(contender, requester, UUID.randomUUID(), email, "shop_worker", "PENDING");
                    contender.commit();
                    return null;
                } catch (SQLException exception) {
                    contender.rollback();
                    return exception;
                }
            } catch (SQLException exception) {
                backendPid.completeExceptionally(exception);
                throw exception;
            }
        }

        private void awaitDatabaseBlock(Connection observer, long contenderPid, long winnerPid)
                throws SQLException, InterruptedException {
            String blockingCheck = "SELECT %d = ANY (pg_blocking_pids(%d))".formatted(winnerPid, contenderPid);
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (System.nanoTime() < deadline) {
                if (queryBoolean(observer, blockingCheck)) {
                    return;
                }
                Thread.sleep(25);
            }
            throw new AssertionError("The contender must wait on the uncommitted winning transaction");
        }
    }

    @Nested
    class DatabaseUpgradedFromV2 extends DatabaseTestSupport {

        @Test
        void upgradesFromV2AndPreservesExistingRowsAndChecksumsThroughCurrentVersion() throws SQLException {
            Flyway v2 = migrationConfiguration(jdbcUrl()).target("2").load();
            assertEquals(2, v2.migrate().migrationsExecuted);
            v2.validate();

            String v1AndV2History = """
                    SELECT concat_ws('|', version, checksum) FROM %s
                    WHERE version IN ('1', '2') AND success ORDER BY installed_rank
                    """.formatted(HISTORY);
            String oldRowsSnapshot = """
                    SELECT json_build_array(
                        (SELECT row_to_json(c) FROM identity_access.customers c),
                        (SELECT row_to_json(e) FROM identity_access.employees e),
                        (SELECT row_to_json(s) FROM identity_access.store_role_assignments s),
                        (SELECT row_to_json(g) FROM identity_access.global_role_assignments g)
                    )::text
                    """;

            try (Connection runtime = runtimeConnection(); Connection migrator = migratorConnection()) {
                assertNull(queryString(migrator, "SELECT to_regclass('" + TABLE + "')::text"));
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.customers
                            (identity_issuer, identity_subject, email, first_name, last_name, preferred_store_version)
                        VALUES ('https://identity.example.test', 'v2-customer', 'v2-customer@example.test',
                                'Test', 'Customer', 3)
                        """));
                UUID employee = insertEmployee(this, runtime);
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.store_role_assignments (employee_id, store_id, role_name)
                        VALUES ('%s', '%s', 'store_manager')
                        """.formatted(employee, UUID.randomUUID())));
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.global_role_assignments (employee_id, role_name)
                        VALUES ('%s', 'super_admin')
                        """.formatted(employee)));
                String oldRows = queryString(runtime, oldRowsSnapshot);
                List<String> oldHistory = queryRows(migrator, v1AndV2History);
                assertEquals(2, oldHistory.size());

                Flyway v3 = migrationConfiguration(jdbcUrl()).target("3").load();
                assertEquals(1, v3.migrate().migrationsExecuted);
                v3.validate();
                assertEquals(0, queryLong(runtime, "SELECT count(*) FROM " + TABLE));

                Flyway current = migrationConfiguration(jdbcUrl()).load();
                current.migrate();
                current.validate();
                assertEquals(oldRows, queryString(runtime, oldRowsSnapshot));
                assertEquals(oldHistory, queryRows(migrator, v1AndV2History));
            }
        }
    }

    private static FluentConfiguration migrationConfiguration(String jdbcUrl) {
        return Flyway.configure()
                .dataSource(jdbcUrl, MIGRATOR_USER, MIGRATOR_PASSWORD)
                .locations("classpath:db/migration")
                .defaultSchema(MIGRATION_SCHEMA)
                .schemas(MIGRATION_SCHEMA, APPLICATION_SCHEMA)
                .createSchemas(false)
                .validateOnMigrate(true)
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .outOfOrder(false);
    }

    private static UUID insertEmployee(DatabaseTestSupport database, Connection connection) throws SQLException {
        UUID identity = UUID.randomUUID();
        return UUID.fromString(database.queryString(connection, """
                INSERT INTO identity_access.employees
                    (identity_issuer, identity_subject, email, first_name, last_name)
                VALUES ('https://identity.example.test', '%s', '%s@example.test', 'Test', 'Employee')
                RETURNING id
                """.formatted(identity, identity)));
    }

    private static UUID insertAttempt(Connection connection, UUID requester, UUID key, String email,
            String role, String status) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO identity_access.employee_provisioning_attempts (
                    requesting_employee_id, idempotency_key, request_hash, target_email, target_first_name,
                    target_last_name, requested_role_name, status, expires_at
                ) VALUES (?, ?, repeat('a', 64), ?, 'Test', 'Target', ?, ?, NOW() + INTERVAL '1 day')
                RETURNING id
                """)) {
            insert.setObject(1, requester);
            insert.setObject(2, key);
            insert.setString(3, email);
            insert.setString(4, role);
            insert.setString(5, status);
            try (var result = insert.executeQuery()) {
                assertTrue(result.next(), "The provisioning attempt must return its generated ID");
                return result.getObject(1, UUID.class);
            }
        }
    }

    private static String testEmail() {
        return UUID.randomUUID() + "@example.test";
    }

    private static String enumExpression(String column, List<String> values) {
        return column + "::text = ANY (ARRAY["
                + values.stream().map(value -> "'" + value + "'::character varying").collect(joining(", "))
                + "]::text[])";
    }

    private static List<String> queryRows(Connection connection, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            while (result.next()) {
                rows.add(result.getString(1));
            }
        }
        return rows;
    }

    private static void assertConstraintViolation(String constraint, DatabaseTestSupport.SqlOperation operation) {
        assertUniqueViolation(constraint, assertThrows(SQLException.class, operation::execute));
    }

    private static void assertUniqueViolation(String constraint, SQLException exception) {
        assertEquals("23505", exception.getSQLState());
        assertTrue(exception.getMessage().contains(constraint), exception::getMessage);
    }

    private static void assertSqlState(String sqlState, DatabaseTestSupport.SqlOperation operation) {
        assertEquals(sqlState, assertThrows(SQLException.class, operation::execute).getSQLState());
    }
}
