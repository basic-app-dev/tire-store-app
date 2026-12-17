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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(60)
class EmployeeAuthorizationMigrationTests {

    private static final String STORE_ROLES = "identity_access.store_role_assignments";
    private static final String GLOBAL_ROLES = "identity_access.global_role_assignments";
    private static final String HISTORY = "flyway_metadata.flyway_schema_history";

    @Nested
    class CleanDatabase extends DatabaseTestSupport {

        @BeforeAll
        void migrateDatabase() {
            Flyway flyway = migrationConfiguration(jdbcUrl()).target("2").load();
            assertEquals(2, flyway.migrate().migrationsExecuted);
            flyway.validate();
        }

        @Test
        void matchesCanonicalTableDefinitions() throws SQLException {
            try (Connection connection = migratorConnection()) {
                // Keep schema qualification in the catalog's deparsed definitions.
                execute(connection, "SET search_path TO pg_catalog");

                assertTableDefinition(connection, STORE_ROLES, true,
                        "CHECK (role_name::text = ANY (ARRAY['shop_worker'::character varying, "
                                + "'store_manager'::character varying]::text[]))",
                        List.of(
                                "CREATE INDEX idx_store_roles_store_active ON " + STORE_ROLES
                                        + " USING btree (store_id, employee_id) WHERE (is_active = true)",
                                "CREATE UNIQUE INDEX store_role_assignments_pkey ON " + STORE_ROLES
                                        + " USING btree (id)",
                                "CREATE UNIQUE INDEX uq_active_employee_store_role ON " + STORE_ROLES
                                        + " USING btree (employee_id, store_id, role_name) WHERE (is_active = true)"
                        ));
                assertTableDefinition(connection, GLOBAL_ROLES, false,
                        "CHECK (role_name::text = 'super_admin'::text)",
                        List.of(
                                "CREATE UNIQUE INDEX global_role_assignments_pkey ON " + GLOBAL_ROLES
                                        + " USING btree (id)",
                                "CREATE UNIQUE INDEX uq_active_employee_global_role ON " + GLOBAL_ROLES
                                        + " USING btree (employee_id, role_name) WHERE (is_active = true)"
                        ));
            }
        }

        @Test
        void storeRolesAreUniquePerEmployeeStoreAndRoleWhileActive() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                String employee = insertEmployee(connection);
                UUID store = UUID.randomUUID();
                String first = insertStoreRole(connection, employee, store, "shop_worker");
                insertStoreRole(connection, employee, store, "store_manager");
                insertStoreRole(connection, employee, UUID.randomUUID(), "shop_worker");
                insertStoreRole(connection, insertEmployee(connection), store, "shop_worker");

                assertSqlState("23514", () -> insertStoreRole(connection, employee, store, "super_admin"));
                assertSqlState("23514", () -> insertStoreRole(connection, employee, store, "customer"));
                assertSqlState("23505", () -> insertStoreRole(connection, employee, store, "shop_worker"));

                revoke(connection, STORE_ROLES, first);
                revoke(connection, STORE_ROLES, insertStoreRole(connection, employee, store, "shop_worker"));
                insertStoreRole(connection, employee, store, "shop_worker");
                String condition = " WHERE employee_id = '%s' AND store_id = '%s' AND role_name = 'shop_worker'"
                        .formatted(employee, store);

                assertEquals(2, queryLong(connection, "SELECT count(*) FROM " + STORE_ROLES
                        + condition + " AND NOT is_active AND revoked_at IS NOT NULL"));
                assertEquals(1, queryLong(connection, "SELECT count(*) FROM " + STORE_ROLES
                        + condition + " AND is_active"));
            }
        }

        @Test
        void globalRolesAreUniquePerEmployeeWhileActive() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                String employee = insertEmployee(connection);
                String first = insertGlobalRole(connection, employee, "super_admin");
                insertGlobalRole(connection, insertEmployee(connection), "super_admin");

                assertSqlState("23514", () -> insertGlobalRole(connection, employee, "store_manager"));
                assertSqlState("23514", () -> insertGlobalRole(connection, employee, "shop_worker"));
                assertSqlState("23505", () -> insertGlobalRole(connection, employee, "super_admin"));

                revoke(connection, GLOBAL_ROLES, first);
                revoke(connection, GLOBAL_ROLES, insertGlobalRole(connection, employee, "super_admin"));
                insertGlobalRole(connection, employee, "super_admin");
                String condition = " WHERE employee_id = '%s'".formatted(employee);

                assertEquals(2, queryLong(connection, "SELECT count(*) FROM " + GLOBAL_ROLES
                        + condition + " AND NOT is_active AND revoked_at IS NOT NULL"));
                assertEquals(1, queryLong(connection, "SELECT count(*) FROM " + GLOBAL_ROLES
                        + condition + " AND is_active"));
            }
        }

        @Test
        void employeeForeignKeysRejectMissingReferencesAndApplyDeleteActions() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                String missing = UUID.randomUUID().toString();
                String subject = insertEmployee(connection);
                String assigningActor = insertEmployee(connection);
                String revokingActor = insertEmployee(connection);
                UUID store = UUID.randomUUID();

                assertSqlState("23503", () -> insertStoreRole(connection, missing, store, "shop_worker"));
                assertSqlState("23503", () -> insertGlobalRole(connection, missing, "super_admin"));

                String storeRole = insertStoreRole(connection, subject, store, "shop_worker");
                String globalRole = insertGlobalRole(connection, subject, "super_admin");
                assertActorReferences(connection, STORE_ROLES, storeRole, missing, assigningActor, revokingActor);
                assertActorReferences(connection, GLOBAL_ROLES, globalRole, missing, assigningActor, revokingActor);

                assertEquals(1, update(connection,
                        "DELETE FROM identity_access.employees WHERE id = '%s'".formatted(assigningActor)));
                assertEquals(1, update(connection,
                        "DELETE FROM identity_access.employees WHERE id = '%s'".formatted(revokingActor)));

                assertNull(queryString(connection,
                        "SELECT assigned_by_employee_id FROM " + STORE_ROLES + " WHERE id = '" + storeRole + "'"));
                assertNull(queryString(connection,
                        "SELECT revoked_by_employee_id FROM " + STORE_ROLES + " WHERE id = '" + storeRole + "'"));
                assertNull(queryString(connection,
                        "SELECT assigned_by_employee_id FROM " + GLOBAL_ROLES + " WHERE id = '" + globalRole + "'"));
                assertNull(queryString(connection,
                        "SELECT revoked_by_employee_id FROM " + GLOBAL_ROLES + " WHERE id = '" + globalRole + "'"));

                assertEquals(1, update(connection,
                        "DELETE FROM identity_access.employees WHERE id = '%s'".formatted(subject)));
                for (String table : List.of(STORE_ROLES, GLOBAL_ROLES)) {
                    assertEquals(0, queryLong(connection,
                            "SELECT count(*) FROM %s WHERE employee_id = '%s'".formatted(table, subject)));
                }
            }
        }

        @Test
        void runtimeCanUseDmlButCannotChangeOwnedTablesOrFlywayHistory() throws SQLException {
            try (Connection connection = runtimeConnection()) {
                assertEquals(RUNTIME_USER, queryString(connection, "SELECT current_user"));
                String employee = insertEmployee(connection);
                String storeRole = insertStoreRole(connection, employee, UUID.randomUUID(), "shop_worker");
                String globalRole = insertGlobalRole(connection, employee, "super_admin");
                assertRuntimeTablePrivileges(connection, STORE_ROLES, storeRole);
                assertRuntimeTablePrivileges(connection, GLOBAL_ROLES, globalRole);

                assertPermissionDenied(() -> execute(connection,
                        "CREATE TABLE identity_access.employee_authorization_privilege_probe (id integer)"));
                assertPermissionDenied(() -> queryLong(connection, "SELECT count(*) FROM " + HISTORY));
                assertPermissionDenied(() -> execute(connection, """
                        INSERT INTO flyway_metadata.flyway_schema_history (
                            installed_rank, version, description, type, script, installed_by, execution_time, success
                        ) VALUES (999, '999', 'unauthorized', 'SQL', 'unauthorized.sql', current_user, 0, true)
                        """));
                assertPermissionDenied(() -> execute(connection, "UPDATE " + HISTORY + " SET success = false"));
                assertPermissionDenied(() -> execute(connection, "DELETE FROM " + HISTORY));
                assertPermissionDenied(() -> execute(connection, "TRUNCATE TABLE " + HISTORY));
            }
            try (Connection connection = migratorConnection()) {
                assertEquals(2, queryLong(connection,
                        "SELECT count(*) FROM " + HISTORY + " WHERE version IN ('1', '2') AND success"));
            }
        }

        private void assertTableDefinition(Connection connection, String table, boolean storeScoped,
                String roleCheck, List<String> indexes) throws SQLException {
            List<String> columns = new ArrayList<>(List.of("id|uuid|true|gen_random_uuid()", "employee_id|uuid|true|"));
            if (storeScoped) {
                columns.add("store_id|uuid|true|");
            }
            columns.addAll(List.of(
                    "role_name|character varying(32)|true|",
                    "is_active|boolean|true|true",
                    "assigned_by_employee_id|uuid|false|",
                    "assigned_at|timestamp with time zone|true|now()",
                    "revoked_by_employee_id|uuid|false|",
                    "revoked_at|timestamp with time zone|false|"
            ));

            assertEquals(columns, catalogRows(connection, """
                    SELECT concat_ws('|', a.attname, format_type(a.atttypid, a.atttypmod),
                                     a.attnotnull::text, coalesce(pg_get_expr(d.adbin, d.adrelid), ''))
                    FROM pg_attribute a
                    LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                    WHERE a.attrelid = '%s'::regclass AND a.attnum > 0 AND NOT a.attisdropped
                    ORDER BY a.attnum
                    """.formatted(table)), table);

            assertEquals(List.of(
                    roleCheck,
                    "FOREIGN KEY (assigned_by_employee_id) REFERENCES identity_access.employees(id) ON DELETE SET NULL",
                    "FOREIGN KEY (employee_id) REFERENCES identity_access.employees(id) ON DELETE CASCADE",
                    "FOREIGN KEY (revoked_by_employee_id) REFERENCES identity_access.employees(id) ON DELETE SET NULL",
                    "PRIMARY KEY (id)"
            ), catalogRows(connection, """
                    SELECT pg_get_constraintdef(oid, true)
                    FROM pg_constraint
                    WHERE conrelid = '%s'::regclass
                    ORDER BY 1
                    """.formatted(table)), table);

            assertEquals(indexes, catalogRows(connection, """
                    SELECT pg_get_indexdef(i.indexrelid)
                    FROM pg_index i
                    JOIN pg_class index_class ON index_class.oid = i.indexrelid
                    WHERE i.indrelid = '%s'::regclass
                    ORDER BY index_class.relname
                    """.formatted(table)), table);

            assertEquals(MIGRATOR_USER, queryString(connection, """
                    SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = '%s'::regclass
                    """.formatted(table)), table);
        }

        private void assertActorReferences(Connection connection, String table, String role, String missing,
                String assigningActor, String revokingActor) throws SQLException {
            String assign = "UPDATE %s SET assigned_by_employee_id = '%%s' WHERE id = '%s'".formatted(table, role);
            String revoke = "UPDATE %s SET revoked_by_employee_id = '%%s' WHERE id = '%s'".formatted(table, role);

            assertSqlState("23503", () -> update(connection, assign.formatted(missing)));
            assertSqlState("23503", () -> update(connection, revoke.formatted(missing)));
            assertEquals(1, update(connection, assign.formatted(assigningActor)));
            assertEquals(1, update(connection, revoke.formatted(revokingActor)));
        }

        private void assertRuntimeTablePrivileges(Connection connection, String table, String id) throws SQLException {
            revoke(connection, table, id);
            assertFalse(queryBoolean(connection, "SELECT is_active FROM " + table + " WHERE id = '" + id + "'"));
            assertEquals(1, update(connection, "DELETE FROM " + table + " WHERE id = '" + id + "'"));
            assertPermissionDenied(() -> execute(connection, "ALTER TABLE " + table + " ADD COLUMN forbidden integer"));
            assertPermissionDenied(() -> execute(connection, "DROP TABLE " + table));
            assertPermissionDenied(() -> execute(connection, "TRUNCATE TABLE " + table));
        }

        private void revoke(Connection connection, String table, String id) throws SQLException {
            assertEquals(1, update(connection, """
                    UPDATE %s SET is_active = FALSE, revoked_at = NOW() WHERE id = '%s'
                    """.formatted(table, id)));
        }

        private String insertEmployee(Connection connection) throws SQLException {
            UUID identity = UUID.randomUUID();
            return queryString(connection, """
                    INSERT INTO identity_access.employees
                        (identity_issuer, identity_subject, email, first_name, last_name)
                    VALUES ('https://identity.example.test', '%s', '%s@example.test', 'Test', 'Employee')
                    RETURNING id
                    """.formatted(identity, identity));
        }

        private String insertStoreRole(Connection connection, String employee, UUID store, String role)
                throws SQLException {
            return queryString(connection, """
                    INSERT INTO identity_access.store_role_assignments (employee_id, store_id, role_name)
                    VALUES ('%s', '%s', '%s') RETURNING id
                    """.formatted(employee, store, role));
        }

        private String insertGlobalRole(Connection connection, String employee, String role) throws SQLException {
            return queryString(connection, """
                    INSERT INTO identity_access.global_role_assignments (employee_id, role_name)
                    VALUES ('%s', '%s') RETURNING id
                    """.formatted(employee, role));
        }
    }

    @Nested
    class DatabaseUpgradedFromV1 extends DatabaseTestSupport {

        @Test
        void preservesV1RecordsAndChecksumWhenApplyingV2() throws SQLException {
            Flyway v1 = migrationConfiguration(jdbcUrl()).target("1").load();
            assertEquals(1, v1.migrate().migrationsExecuted);
            v1.validate();

            String customer = "SELECT row_to_json(c)::text FROM identity_access.customers c";
            String employee = "SELECT row_to_json(e)::text FROM identity_access.employees e";
            String v1Checksum = "SELECT checksum FROM " + HISTORY + " WHERE version = '1'";

            try (Connection runtime = runtimeConnection(); Connection migrator = migratorConnection()) {
                assertNull(queryString(migrator, "SELECT to_regclass('" + STORE_ROLES + "')::text"));
                assertNull(queryString(migrator, "SELECT to_regclass('" + GLOBAL_ROLES + "')::text"));
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.customers
                            (identity_issuer, identity_subject, email, first_name, last_name, preferred_store_version)
                        VALUES ('https://identity.example.test', 'v1-customer', 'v1-customer@example.test',
                                'Test', 'Customer', 3)
                        """));
                assertEquals(1, update(runtime, """
                        INSERT INTO identity_access.employees
                            (identity_issuer, identity_subject, email, first_name, last_name, account_status,
                             lifecycle_version)
                        VALUES ('https://identity.example.test', 'v1-employee', 'v1-employee@example.test',
                                'Test', 'Employee', 'ACTIVE', 2)
                        """));
                String customerBefore = queryString(runtime, customer);
                String employeeBefore = queryString(runtime, employee);
                long checksumBefore = queryLong(migrator, v1Checksum);

                Flyway v2 = migrationConfiguration(jdbcUrl()).target("2").load();
                assertEquals(1, v2.migrate().migrationsExecuted);
                v2.validate();

                assertEquals(customerBefore, queryString(runtime, customer));
                assertEquals(employeeBefore, queryString(runtime, employee));
                assertEquals(checksumBefore, queryLong(migrator, v1Checksum));
                assertEquals(List.of("1", "2"), catalogRows(migrator,
                        "SELECT version FROM " + HISTORY + " WHERE success AND version IS NOT NULL "
                                + "ORDER BY installed_rank"));
                assertEquals(0, queryLong(runtime, "SELECT count(*) FROM " + STORE_ROLES));
                assertEquals(0, queryLong(runtime, "SELECT count(*) FROM " + GLOBAL_ROLES));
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

    private static List<String> catalogRows(Connection connection, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            while (result.next()) {
                values.add(result.getString(1));
            }
        }
        return values;
    }

    private static void assertSqlState(String sqlState, DatabaseTestSupport.SqlOperation operation) {
        SQLException exception = assertThrows(SQLException.class, operation::execute);
        assertEquals(sqlState, exception.getSQLState());
    }
}
