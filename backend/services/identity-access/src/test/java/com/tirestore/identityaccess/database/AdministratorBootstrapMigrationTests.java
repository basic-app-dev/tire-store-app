package com.tirestore.identityaccess.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.tirestore.identityaccess.database.DatabaseTestSupport.APPLICATION_SCHEMA;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATION_SCHEMA;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATOR_PASSWORD;
import static com.tirestore.identityaccess.database.DatabaseTestSupport.MIGRATOR_USER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class AdministratorBootstrapMigrationTests {

    private static final String TABLE = "identity_access.system_bootstrap_state";
    private static final String HISTORY = "flyway_metadata.flyway_schema_history";
    private static final String BOOTSTRAP_KEY = "INITIAL_SUPER_ADMIN";
    private static final String TEST_ISSUER = "https://identity.example.test";

    @Nested
    class CleanDatabase extends DatabaseTestSupport {

        @BeforeAll
        void migrateDatabase() {
            Flyway flyway = migrationConfiguration(jdbcUrl()).target("5").load();
            assertEquals(5, flyway.migrate().migrationsExecuted);
            flyway.validate();
        }

        @Test
        void matchesCanonicalDefinitionAndOwnershipWithoutSeedData() throws SQLException {
            try (Connection connection = migratorConnection()) {
                execute(connection, "SET search_path TO pg_catalog");
                assertEquals(List.of(
                        "bootstrap_key|character varying(64)|true|",
                        "bootstrapped_employee_id|uuid|true|",
                        "identity_issuer|text|true|",
                        "identity_subject|text|true|",
                        "completed_at|timestamp with time zone|true|now()"
                ), queryRows(connection, """
                        SELECT concat_ws('|', a.attname, format_type(a.atttypid, a.atttypmod),
                                         a.attnotnull::text, coalesce(pg_get_expr(d.adbin, d.adrelid), ''))
                        FROM pg_attribute a
                        LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                        WHERE a.attrelid = '%s'::regclass AND a.attnum > 0 AND NOT a.attisdropped
                        ORDER BY a.attnum
                        """.formatted(TABLE)));
                assertEquals(List.of(
                        "CHECK (bootstrap_key::text = 'INITIAL_SUPER_ADMIN'::text)",
                        "FOREIGN KEY (bootstrapped_employee_id) REFERENCES identity_access.employees(id) ON DELETE RESTRICT",
                        "PRIMARY KEY (bootstrap_key)"
                ), queryRows(connection, """
                        SELECT pg_get_constraintdef(oid, true)
                        FROM pg_constraint
                        WHERE conrelid = '%s'::regclass
                        ORDER BY 1
                        """.formatted(TABLE)));
                assertEquals(List.of(
                        "CREATE UNIQUE INDEX system_bootstrap_state_pkey ON " + TABLE + " USING btree (bootstrap_key)"
                ), queryRows(connection, """
                        SELECT pg_get_indexdef(indexrelid) FROM pg_index WHERE indrelid = '%s'::regclass
                        """.formatted(TABLE)));
                assertEquals(MIGRATOR_USER, queryString(connection, """
                        SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = '%s'::regclass
                        """.formatted(TABLE)));
                assertEquals(0, queryLong(connection, "SELECT count(*) FROM " + TABLE));
                assertEquals(0, queryLong(connection, "SELECT count(*) FROM identity_access.employees"));
                assertEquals(0, queryLong(connection, "SELECT count(*) FROM identity_access.global_role_assignments"));
            }
        }

        @Test
        void acceptsOneBootstrapRecordAndRejectsDuplicateOrInvalidKeys() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                connection.setAutoCommit(false);
                try {
                    Employee employee = insertEmployee(this, connection);
                    Employee otherEmployee = insertEmployee(this, connection);

                    assertSqlState(connection, "23514",
                            () -> insertBootstrap(connection, "ANOTHER_ADMIN", employee));
                    insertBootstrap(connection, BOOTSTRAP_KEY, employee);
                    SQLException duplicate = assertSqlState(connection, "23505",
                            () -> insertBootstrap(connection, BOOTSTRAP_KEY, otherEmployee));
                    assertTrue(duplicate.getMessage().contains("system_bootstrap_state_pkey"), duplicate::getMessage);
                    assertSqlState(connection, "23502",
                            () -> update(connection, "UPDATE " + TABLE + " SET identity_subject = NULL"));

                    assertEquals(1, queryLong(connection, "SELECT count(*) FROM " + TABLE));
                    assertEquals(BOOTSTRAP_KEY, queryString(connection, "SELECT bootstrap_key FROM " + TABLE));
                    assertEquals(employee.id().toString(),
                            queryString(connection, "SELECT bootstrapped_employee_id FROM " + TABLE));
                    assertEquals(TEST_ISSUER, queryString(connection, "SELECT identity_issuer FROM " + TABLE));
                    assertEquals(employee.subject().toString(),
                            queryString(connection, "SELECT identity_subject FROM " + TABLE));
                    assertTrue(queryBoolean(connection, "SELECT completed_at IS NOT NULL FROM " + TABLE));
                } finally {
                    connection.rollback();
                }
            }
        }

        @Test
        void restrictsEmployeeDeletionAndRetainsBootstrapStateAfterDeactivation() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                connection.setAutoCommit(false);
                try {
                    Employee employee = insertEmployee(this, connection);
                    Employee missing = new Employee(UUID.randomUUID(), UUID.randomUUID());
                    assertSqlState(connection, "23503", () -> insertBootstrap(connection, BOOTSTRAP_KEY, missing));
                    insertBootstrap(connection, BOOTSTRAP_KEY, employee);

                    String bootstrapRow = "SELECT row_to_json(b)::text FROM " + TABLE + " b";
                    String before = queryString(connection, bootstrapRow);
                    assertSqlState(connection, "23503", () -> update(connection, """
                            DELETE FROM identity_access.employees WHERE id = '%s'
                            """.formatted(employee.id())));
                    assertEquals(1, update(connection, """
                            UPDATE identity_access.employees SET account_status = 'INACTIVE' WHERE id = '%s'
                            """.formatted(employee.id())));

                    assertEquals("INACTIVE", queryString(connection, """
                            SELECT account_status FROM identity_access.employees WHERE id = '%s'
                            """.formatted(employee.id())));
                    assertEquals(before, queryString(connection, bootstrapRow));
                } finally {
                    connection.rollback();
                }
            }
        }

        @Test
        void preservesRuntimeGrantsAndProtectsSchemaAndFlywayHistory() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                assertEquals(RUNTIME_USER, queryString(connection, "SELECT current_user"));
                assertTrue(queryBoolean(connection, """
                        SELECT bool_and(has_table_privilege('%s', privilege))
                        FROM unnest(ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE']) AS privilege
                        """.formatted(TABLE)));
                assertPermissionDenied(() -> execute(connection,
                        "CREATE TABLE identity_access.bootstrap_privilege_probe (id integer)"));
                assertPermissionDenied(() -> execute(connection, "ALTER TABLE " + TABLE + " ADD COLUMN forbidden text"));
                assertPermissionDenied(() -> execute(connection, "DROP TABLE " + TABLE));
                assertPermissionDenied(() -> execute(connection, "TRUNCATE TABLE " + TABLE));
                assertPermissionDenied(() -> queryLong(connection, "SELECT count(*) FROM " + HISTORY));
                assertPermissionDenied(() -> execute(connection, "UPDATE " + HISTORY + " SET success = false"));
            }
        }
    }

    @Nested
    class DatabaseUpgradedFromV1 extends DatabaseTestSupport {

        @Test
        void upgradesThroughV4ToV5AndPreservesEarlierRowsAndChecksums() throws SQLException {
            Flyway v1 = migrationConfiguration(jdbcUrl()).target("1").load();
            assertEquals(1, v1.migrate().migrationsExecuted);
            v1.validate();

            String history = "SELECT concat_ws('|', version, checksum) FROM " + HISTORY + " WHERE success AND ";
            String profileRows = """
                    SELECT json_build_array(
                        (SELECT row_to_json(c) FROM identity_access.customers c),
                        (SELECT row_to_json(e) FROM identity_access.employees e)
                    )::text
                    """;
            String lifecycleRows = """
                    SELECT json_build_array(
                        (SELECT row_to_json(s) FROM identity_access.employee_lifecycle_sync_tasks s),
                        (SELECT row_to_json(a) FROM identity_access.employee_lifecycle_audit_log a)
                    )::text
                    """;

            try (Connection runtime = runtimeConnection(); Connection migrator = migratorConnection()) {
                Employee employee = insertEmployee(this, runtime);
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.customers
                            (identity_issuer, identity_subject, email, first_name, last_name, preferred_store_version)
                        VALUES ('https://identity.example.test', 'bootstrap-upgrade', 'bootstrap-upgrade@example.test',
                                'Test', 'Customer', 3)
                        """));
                String profilesBefore = queryString(runtime, profileRows);
                String v1Checksum = queryString(migrator, history + "version = '1'");

                Flyway v4 = migrationConfiguration(jdbcUrl()).target("4").load();
                assertEquals(3, v4.migrate().migrationsExecuted);
                v4.validate();
                assertEquals(profilesBefore, queryString(runtime, profileRows));
                assertEquals(v1Checksum, queryString(migrator, history + "version = '1'"));
                assertNull(queryString(migrator, "SELECT to_regclass('" + TABLE + "')::text"));

                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.employee_lifecycle_sync_tasks
                            (employee_id, expected_lifecycle_version, operation_type, intended_keycloak_enabled, status)
                        VALUES ('%s', 0, 'REACTIVATE_KEYCLOAK', TRUE, 'COMPLETED')
                        """.formatted(employee.id())));
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.employee_lifecycle_audit_log
                            (employee_id, event_type, from_status, to_status, actor_type)
                        VALUES ('%s', 'REACTIVATED', 'INACTIVE', 'ACTIVE', 'RECOVERY_WORKER')
                        """.formatted(employee.id())));
                String lifecycleBefore = queryString(runtime, lifecycleRows);
                String previousVersions = history + "version IN ('1', '2', '3', '4') ORDER BY installed_rank";
                List<String> checksumsBefore = queryRows(migrator, previousVersions);
                assertEquals(4, checksumsBefore.size());

                Flyway v5 = migrationConfiguration(jdbcUrl()).target("5").load();
                assertEquals(1, v5.migrate().migrationsExecuted);
                v5.validate();

                assertEquals(profilesBefore, queryString(runtime, profileRows));
                assertEquals(lifecycleBefore, queryString(runtime, lifecycleRows));
                assertEquals(checksumsBefore, queryRows(migrator, previousVersions));
                assertEquals(0, queryLong(runtime, "SELECT count(*) FROM " + TABLE));
            }
        }
    }

    private record Employee(UUID id, UUID subject) {}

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

    private static Employee insertEmployee(DatabaseTestSupport database, Connection connection) throws SQLException {
        UUID subject = UUID.randomUUID();
        String id = database.queryString(connection, """
                INSERT INTO identity_access.employees
                    (identity_issuer, identity_subject, email, first_name, last_name, account_status)
                VALUES ('%s', '%s', '%s@example.test', 'Test', 'Employee', 'ACTIVE')
                RETURNING id
                """.formatted(TEST_ISSUER, subject, subject));
        return new Employee(UUID.fromString(id), subject);
    }

    private static void insertBootstrap(Connection connection, String key, Employee employee) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO identity_access.system_bootstrap_state
                    (bootstrap_key, bootstrapped_employee_id, identity_issuer, identity_subject)
                VALUES (?, ?, ?, ?)
                """)) {
            insert.setString(1, key);
            insert.setObject(2, employee.id());
            insert.setString(3, TEST_ISSUER);
            insert.setString(4, employee.subject().toString());
            assertEquals(1, insert.executeUpdate());
        }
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

    private static SQLException assertSqlState(Connection connection, String sqlState,
            DatabaseTestSupport.SqlOperation operation) throws SQLException {
        var savepoint = connection.setSavepoint();
        try {
            SQLException exception = assertThrows(SQLException.class, operation::execute);
            assertEquals(sqlState, exception.getSQLState());
            return exception;
        } finally {
            connection.rollback(savepoint);
            connection.releaseSavepoint(savepoint);
        }
    }
}
