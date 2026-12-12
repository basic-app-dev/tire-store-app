package com.tirestore.identityaccess.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.tirestore.identityaccess.database.DatabaseTestSupport.APPLICATION_SCHEMA;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATION_SCHEMA;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATOR_PASSWORD;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATOR_USER;
import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class EmployeeLifecycleMigrationTests {

    private static final String SYNC_TASKS = "identity_access.employee_lifecycle_sync_tasks";
    private static final String AUDIT_LOG = "identity_access.employee_lifecycle_audit_log";
    private static final String HISTORY = "flyway_metadata.flyway_schema_history";
    private static final List<String> OPERATIONS = List.of("DEACTIVATE_KEYCLOAK", "REACTIVATE_KEYCLOAK", "RESEND_INVITATION");
    private static final List<String> SYNC_STATUSES = List.of("PENDING", "COMPLETED", "SUPERSEDED", "FAILED");
    private static final List<String> AUDIT_EVENTS = List.of(
            "BOOTSTRAP_CREATED", "PROVISIONED", "INVITATION_SENT", "ACTIVATED", "DEACTIVATED", "REACTIVATED"
    );
    private static final List<String> ACTOR_TYPES = List.of("EMPLOYEE", "SYSTEM_BOOTSTRAP", "RECOVERY_WORKER");

    @Nested
    class CleanDatabase extends DatabaseTestSupport {

        @BeforeAll
        void migrateDatabase() {
            Flyway flyway = migrationConfiguration(jdbcUrl()).target("4").load();
            assertEquals(4, flyway.migrate().migrationsExecuted);
            flyway.validate();
        }

        @Test
        void matchesCanonicalColumnsConstraintsIndexesAndOwnership() throws SQLException {
            try (Connection connection = migratorConnection()) {
                execute(connection, "SET search_path TO pg_catalog");
                assertTableDefinition(connection, SYNC_TASKS, List.of(
                        "id|uuid|true|gen_random_uuid()",
                        "employee_id|uuid|true|",
                        "operation_id|uuid|true|gen_random_uuid()",
                        "expected_lifecycle_version|bigint|true|",
                        "operation_type|character varying(32)|true|",
                        "intended_keycloak_enabled|boolean|false|",
                        "status|character varying(24)|true|",
                        "attempt_count|integer|true|0",
                        "next_retry_at|timestamp with time zone|true|now()",
                        "failure_reason|character varying(256)|false|",
                        "worker_owner|character varying(128)|false|",
                        "lease_expires_at|timestamp with time zone|false|",
                        "task_version|integer|true|0",
                        "created_at|timestamp with time zone|true|now()",
                        "updated_at|timestamp with time zone|true|now()"
                ), List.of(
                        enumCheck("operation_type", OPERATIONS),
                        enumCheck("status", SYNC_STATUSES),
                        "FOREIGN KEY (employee_id) REFERENCES identity_access.employees(id) ON DELETE CASCADE",
                        "PRIMARY KEY (id)",
                        "UNIQUE (employee_id, operation_id)"
                ), List.of(
                        "CREATE UNIQUE INDEX employee_lifecycle_sync_tasks_pkey ON " + SYNC_TASKS
                                + " USING btree (id)",
                        "CREATE INDEX idx_lifecycle_sync_poll ON " + SYNC_TASKS
                                + " USING btree (status, next_retry_at, lease_expires_at) WHERE ((status)::text = 'PENDING'::text)",
                        "CREATE UNIQUE INDEX uq_lifecycle_sync_employee_op ON " + SYNC_TASKS
                                + " USING btree (employee_id, operation_id)"
                ));

                assertTableDefinition(connection, AUDIT_LOG, List.of(
                        "id|uuid|true|gen_random_uuid()",
                        "employee_id|uuid|true|",
                        "event_type|character varying(32)|true|",
                        "from_status|character varying(32)|false|",
                        "to_status|character varying(32)|true|",
                        "actor_employee_id|uuid|false|",
                        "actor_type|character varying(32)|true|",
                        "reason|character varying(256)|false|",
                        "correlation_id|uuid|false|",
                        "created_at|timestamp with time zone|true|now()"
                ), List.of(
                        enumCheck("actor_type", ACTOR_TYPES),
                        enumCheck("event_type", AUDIT_EVENTS),
                        "FOREIGN KEY (actor_employee_id) REFERENCES identity_access.employees(id) ON DELETE SET NULL",
                        "FOREIGN KEY (employee_id) REFERENCES identity_access.employees(id) ON DELETE RESTRICT",
                        "PRIMARY KEY (id)"
                ), List.of(
                        "CREATE UNIQUE INDEX employee_lifecycle_audit_log_pkey ON " + AUDIT_LOG
                                + " USING btree (id)",
                        "CREATE INDEX idx_emp_audit_employee ON " + AUDIT_LOG
                                + " USING btree (employee_id, created_at DESC)"
                ));
            }
        }

        @Test
        void acceptsCanonicalSyncOperationsAndStatusesAndRejectsUnknownValues() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID employee = insertEmployee(this, connection);
                for (String status : SYNC_STATUSES) {
                    insertSyncTask(connection, employee, UUID.randomUUID(), "DEACTIVATE_KEYCLOAK", false, status);
                }
                insertSyncTask(connection, employee, UUID.randomUUID(), "REACTIVATE_KEYCLOAK", true, "PENDING");
                UUID invitation = insertSyncTask(connection, employee, UUID.randomUUID(),
                        "RESEND_INVITATION", null, "PENDING");

                assertNull(queryString(connection, "SELECT intended_keycloak_enabled FROM %s WHERE id = '%s'"
                        .formatted(SYNC_TASKS, invitation)));
                assertSqlState("23514", () -> insertSyncTask(connection, employee, UUID.randomUUID(),
                        "DELETE_KEYCLOAK", false, "PENDING"));
                assertSqlState("23514", () -> insertSyncTask(connection, employee, UUID.randomUUID(),
                        "DEACTIVATE_KEYCLOAK", false, "UNKNOWN"));
            }
        }

        @Test
        void preventsDuplicateOperationsPerEmployee() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID employee = insertEmployee(this, connection);
                UUID otherEmployee = insertEmployee(this, connection);
                UUID operation = UUID.randomUUID();

                insertSyncTask(connection, employee, operation, "DEACTIVATE_KEYCLOAK", false, "COMPLETED");
                SQLException duplicate = assertSqlState("23505", () -> insertSyncTask(connection, employee, operation,
                        "RESEND_INVITATION", null, "PENDING"));
                assertTrue(duplicate.getMessage().contains("uq_lifecycle_sync_employee_op"), duplicate::getMessage);
                insertSyncTask(connection, otherEmployee, operation, "DEACTIVATE_KEYCLOAK", false, "PENDING");

                assertEquals(2, queryLong(connection, "SELECT count(*) FROM %s WHERE operation_id = '%s'"
                        .formatted(SYNC_TASKS, operation)));
            }
        }

        @Test
        void acceptsCanonicalAuditEventsAndActorTypesAndRejectsUnknownValues() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID employee = insertEmployee(this, connection);
                for (String event : AUDIT_EVENTS) {
                    String actorType = event.equals("BOOTSTRAP_CREATED") ? "SYSTEM_BOOTSTRAP" : "EMPLOYEE";
                    insertAuditEvent(connection, employee, event, actorType);
                }
                insertAuditEvent(connection, employee, "INVITATION_SENT", "RECOVERY_WORKER");

                assertEquals(7, queryLong(connection, "SELECT count(*) FROM %s WHERE employee_id = '%s'"
                        .formatted(AUDIT_LOG, employee)));
                assertSqlState("23514", () -> insertAuditEvent(connection, employee, "DELETED", "EMPLOYEE"));
                assertSqlState("23514", () -> insertAuditEvent(connection, employee, "ACTIVATED", "CUSTOMER"));
            }
        }

        @Test
        void rejectsMissingReferencesAndAppliesLifecycleDeleteActions() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                UUID employee = insertEmployee(this, connection);
                UUID actor = insertEmployee(this, connection);
                UUID missing = UUID.randomUUID();
                assertSqlState("23503", () -> insertSyncTask(connection, missing, UUID.randomUUID(),
                        "DEACTIVATE_KEYCLOAK", false, "PENDING"));
                assertSqlState("23503", () -> insertAuditEvent(connection, missing, "ACTIVATED", "EMPLOYEE"));

                UUID syncTask = insertSyncTask(connection, employee, UUID.randomUUID(),
                        "DEACTIVATE_KEYCLOAK", false, "PENDING");
                UUID auditEvent = insertAuditEvent(connection, employee, "ACTIVATED", "EMPLOYEE");
                String associateActor = "UPDATE %s SET actor_employee_id = '%s' WHERE id = '%s'";
                assertSqlState("23503", () -> update(connection, associateActor.formatted(AUDIT_LOG, missing, auditEvent)));
                assertEquals(1, update(connection, associateActor.formatted(AUDIT_LOG, actor, auditEvent)));

                assertSqlState("23503", () -> update(connection, "DELETE FROM identity_access.employees WHERE id = '%s'"
                        .formatted(employee)));
                assertEquals(1, queryLong(connection, "SELECT count(*) FROM %s WHERE id = '%s'"
                        .formatted(SYNC_TASKS, syncTask)));
                assertEquals(1, update(connection, "DELETE FROM identity_access.employees WHERE id = '%s'"
                        .formatted(actor)));
                assertNull(queryString(connection, "SELECT actor_employee_id FROM %s WHERE id = '%s'"
                        .formatted(AUDIT_LOG, auditEvent)));

                UUID syncOnlyEmployee = insertEmployee(this, connection);
                UUID cascadedTask = insertSyncTask(connection, syncOnlyEmployee, UUID.randomUUID(),
                        "DEACTIVATE_KEYCLOAK", false, "PENDING");
                assertEquals(1, update(connection, "DELETE FROM identity_access.employees WHERE id = '%s'"
                        .formatted(syncOnlyEmployee)));
                assertEquals(0, queryLong(connection, "SELECT count(*) FROM %s WHERE id = '%s'"
                        .formatted(SYNC_TASKS, cascadedTask)));
            }
        }

        @Test
        void runtimeHasLifecycleDmlGrantsAndCannotChangeTableDefinitionsOrFlywayHistory() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                assertEquals(RUNTIME_USER, queryString(connection, "SELECT current_user"));
                UUID employee = insertEmployee(this, connection);
                UUID syncTask = insertSyncTask(connection, employee, UUID.randomUUID(),
                        "DEACTIVATE_KEYCLOAK", false, "PENDING");
                UUID auditEvent = insertAuditEvent(connection, employee, "ACTIVATED", "EMPLOYEE");
                assertSqlState("23502", () -> update(connection, "UPDATE %s SET status = NULL WHERE id = '%s'"
                        .formatted(SYNC_TASKS, syncTask)));
                assertSqlState("23502", () -> update(connection, "UPDATE %s SET to_status = NULL WHERE id = '%s'"
                        .formatted(AUDIT_LOG, auditEvent)));

                for (String table : List.of(SYNC_TASKS, AUDIT_LOG)) {
                    assertTrue(queryBoolean(connection, """
                            SELECT bool_and(has_table_privilege('%s', privilege))
                            FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE']) AS privilege
                            """.formatted(table)), table);
                    assertPermissionDenied(() -> execute(connection, "ALTER TABLE " + table + " ADD COLUMN forbidden text"));
                    assertPermissionDenied(() -> execute(connection, "DROP TABLE " + table));
                    assertPermissionDenied(() -> execute(connection, "TRUNCATE TABLE " + table));
                }
                assertPermissionDenied(() -> execute(connection,
                        "CREATE TABLE identity_access.employee_lifecycle_privilege_probe (id integer)"));
                assertPermissionDenied(() -> queryLong(connection, "SELECT count(*) FROM " + HISTORY));
                assertPermissionDenied(() -> execute(connection, "UPDATE " + HISTORY + " SET success = false"));
            }
        }

        private void assertTableDefinition(Connection connection, String table, List<String> columns,
                List<String> constraints, List<String> indexes) throws SQLException {
            assertEquals(columns, queryRows(connection, """
                    SELECT concat_ws('|', a.attname, format_type(a.atttypid, a.atttypmod),
                                     a.attnotnull::text, coalesce(pg_get_expr(d.adbin, d.adrelid), ''))
                    FROM pg_attribute a
                    LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                    WHERE a.attrelid = '%s'::regclass AND a.attnum > 0 AND NOT a.attisdropped
                    ORDER BY a.attnum
                    """.formatted(table)), table);
            assertEquals(constraints, queryRows(connection, """
                    SELECT pg_get_constraintdef(oid, true)
                    FROM pg_constraint
                    WHERE conrelid = '%s'::regclass
                    ORDER BY 1
                    """.formatted(table)), table);
            assertEquals(indexes, queryRows(connection, """
                    SELECT pg_get_indexdef(i.indexrelid)
                    FROM pg_index i
                    JOIN pg_class c ON c.oid = i.indexrelid
                    WHERE i.indrelid = '%s'::regclass
                    ORDER BY c.relname
                    """.formatted(table)), table);
            assertEquals(MIGRATOR_USER, queryString(connection,
                    "SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = '%s'::regclass".formatted(table)), table);
        }
    }

    @Nested
    class DatabaseUpgradedFromV3 extends DatabaseTestSupport {

        @Test
        void preservesProvisioningDataAndPreviousChecksumsWhenApplyingV4() throws SQLException {
            Flyway v3 = migrationConfiguration(jdbcUrl()).target("3").load();
            assertEquals(3, v3.migrate().migrationsExecuted);
            v3.validate();

            String priorHistory = """
                    SELECT concat_ws('|', version, checksum) FROM %s
                    WHERE version IN ('1', '2', '3') AND success ORDER BY installed_rank
                    """.formatted(HISTORY);
            String priorRows = """
                    SELECT json_build_array(
                        (SELECT row_to_json(e) FROM identity_access.employees e),
                        (SELECT row_to_json(p) FROM identity_access.employee_provisioning_attempts p)
                    )::text
                    """;

            try (Connection runtime = runtimeConnection(); Connection migrator = migratorConnection()) {
                assertNull(queryString(migrator, "SELECT to_regclass('" + SYNC_TASKS + "')::text"));
                assertNull(queryString(migrator, "SELECT to_regclass('" + AUDIT_LOG + "')::text"));
                UUID requester = insertEmployee(this, runtime);
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.employee_provisioning_attempts (
                            requesting_employee_id, idempotency_key, request_hash, target_email, target_first_name,
                            target_last_name, requested_role_name, status, expires_at
                        ) VALUES ('%s', '%s', repeat('b', 64), 'lifecycle-upgrade@example.test', 'Test',
                                  'Target', 'super_admin', 'COMPLETED', NOW() + INTERVAL '60 days')
                        """.formatted(requester, UUID.randomUUID())));
                String rowsBefore = queryString(runtime, priorRows);
                List<String> historyBefore = queryRows(migrator, priorHistory);
                assertEquals(3, historyBefore.size());

                Flyway v4 = migrationConfiguration(jdbcUrl()).target("4").load();
                assertEquals(1, v4.migrate().migrationsExecuted);
                v4.validate();

                assertEquals(rowsBefore, queryString(runtime, priorRows));
                assertEquals(historyBefore, queryRows(migrator, priorHistory));
                assertEquals(0, queryLong(runtime, "SELECT count(*) FROM " + SYNC_TASKS));
                assertEquals(0, queryLong(runtime, "SELECT count(*) FROM " + AUDIT_LOG));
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

    private static UUID insertSyncTask(Connection connection, UUID employee, UUID operation,
            String operationType, Boolean intendedEnabled, String status) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO identity_access.employee_lifecycle_sync_tasks
                    (employee_id, operation_id, expected_lifecycle_version, operation_type, intended_keycloak_enabled, status)
                VALUES (?, ?, 2, ?, ?, ?) RETURNING id
                """)) {
            insert.setObject(1, employee);
            insert.setObject(2, operation);
            insert.setString(3, operationType);
            insert.setObject(4, intendedEnabled, Types.BOOLEAN);
            insert.setString(5, status);
            return insertId(insert);
        }
    }

    private static UUID insertAuditEvent(Connection connection, UUID employee, String eventType, String actorType)
            throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO identity_access.employee_lifecycle_audit_log (employee_id, event_type, to_status, actor_type)
                VALUES (?, ?, 'ACTIVE', ?) RETURNING id
                """)) {
            insert.setObject(1, employee);
            insert.setString(2, eventType);
            insert.setString(3, actorType);
            return insertId(insert);
        }
    }

    private static UUID insertId(PreparedStatement insert) throws SQLException {
        try (var result = insert.executeQuery()) {
            assertTrue(result.next(), "The inserted row must return its generated ID");
            return result.getObject(1, UUID.class);
        }
    }

    private static String enumCheck(String column, List<String> values) {
        return "CHECK (" + column + "::text = ANY (ARRAY["
                + values.stream().map(value -> "'" + value + "'::character varying").collect(joining(", "))
                + "]::text[]))";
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

    private static SQLException assertSqlState(String sqlState, DatabaseTestSupport.SqlOperation operation) {
        SQLException exception = assertThrows(SQLException.class, operation::execute);
        assertEquals(sqlState, exception.getSQLState());
        return exception;
    }
}
