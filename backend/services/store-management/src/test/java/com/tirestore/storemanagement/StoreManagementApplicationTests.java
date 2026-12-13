package com.tirestore.storemanagement;

import com.tirestore.storemanagementfixture.SchemaValidationProbe;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static com.tirestore.storemanagement.StoreManagementDatabase.ADMIN;
import static com.tirestore.storemanagement.StoreManagementDatabase.DATABASE;
import static com.tirestore.storemanagement.StoreManagementDatabase.MIGRATOR;
import static com.tirestore.storemanagement.StoreManagementDatabase.PEER_DATABASE;
import static com.tirestore.storemanagement.StoreManagementDatabase.PEER_RUNTIME;
import static com.tirestore.storemanagement.StoreManagementDatabase.RUNTIME;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@Execution(ExecutionMode.SAME_THREAD)
class StoreManagementApplicationTests {

    private static final String INITIAL = "classpath:db/test-migration/initial";
    private static final String SUBSEQUENT = INITIAL + ",classpath:db/test-migration/subsequent";
    private static final String PENDING = SUBSEQUENT + ",classpath:db/test-migration/pending";
    private static final String HISTORY = "flyway_metadata.flyway_schema_history";
    private static final StoreManagementDatabase database = new StoreManagementDatabase();

    @Container
    static final PostgreSQLContainer postgres = database.postgres;

    private static ConfigurableApplicationContext application;
    private static List<String> provisionedExtensions;

    @BeforeAll
    static void provisionAndMigrate() throws Exception {
        database.provisionStoreManagement();
        database.provisionPeer();
        try (var admin = database.admin()) {
            provisionedExtensions = extensions(admin);
        }
        application = database.startApplication(false, INITIAL);
    }

    @AfterAll
    static void closeApplication() {
        if (application != null) {
            application.close();
        }
    }

    @Test
    void contextLoads() throws SQLException {
        assertTrue(application.isActive());
        try (var connection = application.getBean(DataSource.class).getConnection()) {
            assertEquals(RUNTIME + ":" + DATABASE, identity(connection));
        }
    }

    @Test
    void hibernateValidatesTheDomainSchemaWithoutCreatingMissingTables() throws SQLException {
        var settings = application.getBean(EntityManagerFactory.class).getProperties();
        assertEquals("validate", String.valueOf(settings.get("hibernate.hbm2ddl.auto")));
        assertEquals("store_management", settings.get("hibernate.default_schema"));

        var datasource = application.getBean(DataSource.class);
        var registry = new StandardServiceRegistryBuilder()
                .applySetting("jakarta.persistence.nonJtaDataSource", datasource)
                .applySetting("hibernate.hbm2ddl.auto", settings.get("hibernate.hbm2ddl.auto"))
                .applySetting("hibernate.default_schema", settings.get("hibernate.default_schema"))
                .build();
        try {
            var metadata = new MetadataSources(registry).addAnnotatedClass(SchemaValidationProbe.class).buildMetadata();
            var missingTable = assertThrows(SchemaManagementException.class, () -> {
                try (var sessionFactory = metadata.buildSessionFactory()) {
                    assertTrue(sessionFactory.isOpen());
                }
            });
            String message = missingTable.getMessage();
            assertTrue(message.contains("missing table") && message.contains("isolation_missing_for_validation"),
                    missingTable::getMessage);
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
        try (var runtime = datasource.getConnection()) {
            assertEquals("true", one(runtime, """
                SELECT (to_regclass('store_management.isolation_missing_for_validation') IS NULL)::text
                """));
        }
    }

    @Test
    void separatesRuntimeAndMigrationIdentitiesAndOwnsObjectsInExpectedSchemas() throws SQLException {
        var flyway = application.getBean(Flyway.class).getConfiguration();
        assertEquals("flyway_metadata", flyway.getDefaultSchema());
        assertArrayEquals(new String[]{"flyway_metadata", "store_management"}, flyway.getSchemas());
        try (var migrator = flyway.getDataSource().getConnection();
             var runtime = database.runtime(DATABASE);
             var admin = database.admin()) {
            assertEquals(MIGRATOR + ":" + DATABASE, identity(migrator));
            assertRuntimeIsolation(runtime);
            assertEquals(List.of(
                    "flyway_metadata.flyway_schema_history:" + MIGRATOR,
                    "store_management.isolation_bay_hold:" + MIGRATOR,
                    "store_management.isolation_location:" + MIGRATOR),
                    strings(admin, """
                        SELECT nspname || '.' || relname || ':' || pg_get_userbyid(relowner)
                        FROM pg_class JOIN pg_namespace ON relnamespace = pg_namespace.oid
                        WHERE relname IN ('flyway_schema_history', 'isolation_bay_hold', 'isolation_location')
                        ORDER BY nspname, relname
                        """));
            assertTrue(history(admin).contains("1:" + MIGRATOR + ":true"));
        }
    }

    @Test
    void usesAdminOwnedPostgisAndBtreeGistInTheDomainSchema() throws SQLException {
        try (var admin = database.admin(); var peer = database.peer()) {
            assertEquals(List.of("btree_gist:store_management:" + ADMIN, "postgis:store_management:" + ADMIN),
                    strings(admin, """
                        SELECT extname || ':' || nspname || ':' || pg_get_userbyid(extowner)
                        FROM pg_extension JOIN pg_namespace ON extnamespace = pg_namespace.oid
                        WHERE extname IN ('postgis', 'btree_gist') ORDER BY extname
                        """));
            assertEquals(provisionedExtensions, extensions(admin), "Flyway must keep the provisioned extension objects");
            assertTrue(extensions(peer).isEmpty(), "Extensions must stay out of the peer database");
        }
    }

    @Test
    void queriesGeographyWithARealGistIndexAndMeterDistances() throws SQLException {
        try (var runtime = database.runtime(DATABASE)) {
            runtime.setAutoCommit(false);
            try {
                execute(runtime, """
                    INSERT INTO store_management.isolation_location (label, location) VALUES
                      ('spatial-origin', ST_SetSRID(ST_MakePoint(0, 0), 4326)::geography),
                      ('spatial-near', ST_SetSRID(ST_MakePoint(0.01, 0), 4326)::geography),
                      ('spatial-far', ST_SetSRID(ST_MakePoint(0.03, 0), 4326)::geography)
                    """);
                assertEquals(List.of("spatial-near", "spatial-origin"), strings(runtime, """
                    SELECT label FROM store_management.isolation_location
                    WHERE label LIKE 'spatial-%'
                      AND ST_DWithin(location, ST_SetSRID(ST_MakePoint(0, 0), 4326)::geography, 1500)
                    ORDER BY label
                    """));
                assertEquals("geography:4326:POINT", one(runtime, """
                    SELECT pg_typeof(location)::text || ':' || ST_SRID(location) || ':' || GeometryType(location::geometry)
                    FROM store_management.isolation_location WHERE label = 'spatial-origin'
                    """));
                assertEquals("gist", one(runtime, """
                    SELECT amname FROM pg_class JOIN pg_am ON pg_class.relam = pg_am.oid
                    WHERE pg_class.oid = 'store_management.isolation_location_gist'::regclass
                    """));
            } finally {
                runtime.rollback();
            }
        }
    }

    @Test
    void rejectsOverlappingHalfOpenHoldsForOnlyTheSameBay() throws SQLException {
        try (var runtime = database.runtime(DATABASE)) {
            runtime.setAutoCommit(false);
            try {
                insertHold(runtime, 1, "09:00", "10:00");
                insertHold(runtime, 1, "10:00", "11:00");
                insertHold(runtime, 1, "12:00", "13:00");
                var checkpoint = runtime.setSavepoint();
                assertSqlState("23P01", () -> insertHold(runtime, 1, "09:30", "10:30"));
                runtime.rollback(checkpoint);
                insertHold(runtime, 2, "09:30", "10:30");
                assertEquals("4", one(runtime, "SELECT count(*) FROM store_management.isolation_bay_hold"));
            } finally {
                runtime.rollback();
            }
        }
    }

    @Test
    void runtimeCanUseDomainDmlAndSequenceButCannotExecuteDdl() throws SQLException {
        try (var runtime = database.runtime(DATABASE)) {
            assertDomainCrud(runtime);
        }
        denyRuntime("CREATE TABLE store_management.isolation_ddl_probe (id INT)");
        denyRuntime("ALTER TABLE store_management.isolation_location ADD COLUMN unauthorized INT");
        denyRuntime("DROP TABLE store_management.isolation_location");
        denyRuntime("CREATE SCHEMA isolation_ddl_probe");
    }

    @Test
    void deniesAccessToTheProvisionedPeerDatabaseAndPrivatePeerSchema() throws SQLException {
        try (var peer = database.peer(); var admin = database.admin(); var runtime = database.runtime(DATABASE)) {
            assertEquals(PEER_RUNTIME + ":" + PEER_DATABASE, identity(peer));
            assertEquals("false", one(runtime, """
                SELECT has_database_privilege(current_user, 'automotive_product_db', 'CONNECT')::text
                """));
            assertEquals("0", one(admin, """
                SELECT count(*) FROM pg_database d CROSS JOIN LATERAL aclexplode(d.datacl) a
                WHERE datname IN ('store_management_db', 'automotive_product_db')
                  AND a.grantee = 0 AND a.privilege_type = 'CONNECT'
                """), "PUBLIC must not connect to either provisioned database");
            assertSqlState("42501", () -> {
                try (var connection = database.runtime(PEER_DATABASE)) {
                    assertTrue(connection.isValid(5));
                }
            });
            // Exercise schema ACLs with the provisioned peer owner inside the disposable database.
            admin.setAutoCommit(false);
            try {
                execute(admin, "CREATE SCHEMA automotive_product AUTHORIZATION automotive_product_migrator");
                execute(admin, "SET LOCAL ROLE automotive_product_migrator");
                execute(admin, "CREATE TABLE automotive_product.isolation_peer_probe (id INT)");
                admin.commit();
            } finally {
                admin.rollback();
            }
            try {
                assertEquals("false", one(runtime, """
                    SELECT has_schema_privilege(current_user, 'automotive_product', 'USAGE')::text
                    """));
                denyRuntime("SELECT id FROM automotive_product.isolation_peer_probe");
            } finally {
                execute(admin, "DROP TABLE automotive_product.isolation_peer_probe");
                execute(admin, "DROP SCHEMA automotive_product");
                admin.commit();
            }
        }
    }

    @Test
    void protectsHistoryAcrossMigrationsAndRepeatedProvisioning() throws Exception {
        try (var admin = database.admin(); var runtime = database.runtime(DATABASE)) {
            assertEquals(List.of("1:" + MIGRATOR + ":true"), history(admin));
            assertHistoryProtected(admin);
            try (var next = database.startApplication(false, SUBSEQUENT)) {
                assertTrue(next.isActive());
            }
            var applied = List.of("1:" + MIGRATOR + ":true", "2:" + MIGRATOR + ":true");
            assertEquals(applied, history(admin));
            assertHistoryProtected(admin);

            execute(runtime, """
                INSERT INTO store_management.isolation_location (label, location, note)
                VALUES ('reprovision-sentinel', ST_SetSRID(ST_MakePoint(1, 1), 4326)::geography, 'preserve this')
                """);
            try {
                var objects = objectIdentities(admin);
                database.provisionStoreManagement();
                assertEquals(objects, objectIdentities(admin));
                assertEquals(provisionedExtensions, extensions(admin));
                assertEquals("preserve this", one(runtime, """
                    SELECT note FROM store_management.isolation_location WHERE label = 'reprovision-sentinel'
                    """));
                assertEquals(applied, history(admin));
                assertHistoryProtected(admin);
                try (var freshRuntime = database.runtime(DATABASE)) {
                    assertRuntimeIsolation(freshRuntime);
                    assertDomainCrud(freshRuntime);
                }
            } finally {
                execute(runtime, "DELETE FROM store_management.isolation_location WHERE label = 'reprovision-sentinel'");
            }
        }
    }

    @Test
    void startsProdWithOnlyRuntimeCredentialsAndLeavesMigrationsPending() throws SQLException {
        try (var admin = database.admin()) {
            var before = history(admin);
            try (var production = database.startApplication(true, PENDING);
                 var runtime = production.getBean(DataSource.class).getConnection()) {
                var environment = production.getEnvironment();
                assertTrue(production.isActive());
                assertEquals(Boolean.FALSE, environment.getProperty("spring.flyway.enabled", Boolean.class));
                assertNull(environment.getProperty("STORE_MANAGEMENT_MIGRATOR_USERNAME"));
                assertNull(environment.getProperty("STORE_MANAGEMENT_MIGRATOR_PASSWORD"));
                assertTrue(production.getBeansOfType(Flyway.class).isEmpty());
                assertEquals(RUNTIME + ":" + DATABASE, identity(runtime));
                assertEquals(before, history(admin));
                assertEquals("true", one(admin, "SELECT (to_regclass('store_management.isolation_pending') IS NULL)::text"));
            }
        }
    }

    private static void assertHistoryProtected(Connection admin) throws SQLException {
        assertTrue(strings(admin, """
            SELECT privilege FROM unnest(ARRAY['INSERT','UPDATE','DELETE','TRUNCATE']) AS p(privilege)
            WHERE has_table_privilege('store_management_app', 'flyway_metadata.flyway_schema_history', privilege)
            """).isEmpty(), "Runtime must lack every history mutation privilege");
        assertEquals("false", one(admin, """
            SELECT (has_schema_privilege('store_management_app', 'flyway_metadata', 'USAGE')
                OR has_any_column_privilege('store_management_app', 'flyway_metadata.flyway_schema_history', 'INSERT,UPDATE'))::text
            """));
        denyRuntime("""
            INSERT INTO flyway_metadata.flyway_schema_history
              (installed_rank, version, description, type, script, installed_by, execution_time, success)
            VALUES (-1, '999999', 'permission probe', 'SQL', 'V999999__probe.sql', current_user, 0, true)
            """);
        denyRuntime("UPDATE " + HISTORY + " SET description = 'permission probe' WHERE version = '1'");
        denyRuntime("DELETE FROM " + HISTORY + " WHERE version = '1'");
        denyRuntime("TRUNCATE " + HISTORY);
    }

    private static void assertRuntimeIsolation(Connection runtime) throws SQLException {
        assertEquals(RUNTIME + ":" + DATABASE, identity(runtime));
        assertEquals("store_management", one(runtime, "SELECT current_schema()"));
        assertEquals("true", one(runtime, """
            SELECT (NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)
                AND NOT EXISTS (SELECT 1 FROM pg_auth_members WHERE member = r.oid)
                AND has_schema_privilege(current_user, 'store_management', 'USAGE')
                AND NOT has_schema_privilege(current_user, 'store_management', 'CREATE')
                AND NOT has_database_privilege(current_user, current_database(), 'CREATE'))::text
            FROM pg_roles r WHERE rolname = current_user
            """), "Runtime must retain domain USAGE and lack administrative access");
    }

    private static void assertDomainCrud(Connection runtime) throws SQLException {
        assertEquals("true", one(runtime, """
            SELECT has_sequence_privilege(current_user,
                pg_get_serial_sequence('store_management.isolation_location', 'id'), 'USAGE')::text
            """), "Runtime must have identity sequence usage");
        runtime.setAutoCommit(false);
        try {
            var id = one(runtime, """
                INSERT INTO store_management.isolation_location (label, location)
                VALUES ('crud-probe', ST_SetSRID(ST_MakePoint(1, 1), 4326)::geography)
                RETURNING id
                """);
            assertTrue(Long.parseLong(id) > 0);
            assertEquals("crud-probe", one(runtime, "SELECT label FROM store_management.isolation_location WHERE id = " + id));
            assertEquals(1, execute(runtime, "UPDATE store_management.isolation_location SET label = 'crud-updated' WHERE id = " + id));
            assertEquals("crud-updated", one(runtime, "SELECT label FROM store_management.isolation_location WHERE id = " + id));
            assertEquals(1, execute(runtime, "DELETE FROM store_management.isolation_location WHERE id = " + id));
        } finally {
            runtime.rollback();
            runtime.setAutoCommit(true);
        }
    }

    private static String identity(Connection connection) throws SQLException {
        return one(connection, "SELECT current_user || ':' || current_database()");
    }

    private static List<String> extensions(Connection connection) throws SQLException {
        return strings(connection, """
            SELECT extname || ':' || oid || ':' || extnamespace || ':' || extowner || ':' || extversion
            FROM pg_extension WHERE extname IN ('postgis', 'btree_gist') ORDER BY extname
            """);
    }

    private static String objectIdentities(Connection admin) throws SQLException {
        return one(admin, """
            SELECT ARRAY[(SELECT oid FROM pg_database WHERE datname = current_database()),
                'store_management_app'::regrole::oid, 'store_management_migrator'::regrole::oid,
                'store_management'::regnamespace::oid, 'flyway_metadata'::regnamespace::oid,
                'store_management.isolation_location'::regclass::oid,
                'store_management.isolation_location_id_seq'::regclass::oid,
                'store_management.isolation_bay_hold'::regclass::oid,
                'flyway_metadata.flyway_schema_history'::regclass::oid]::text
            """);
    }

    private static List<String> history(Connection admin) throws SQLException {
        return strings(admin, "SELECT version || ':' || installed_by || ':' || success::text FROM "
                + HISTORY + " ORDER BY installed_rank");
    }

    private static void insertHold(Connection connection, long bay, String start, String end) throws SQLException {
        try (var statement = connection.prepareStatement("""
            INSERT INTO store_management.isolation_bay_hold (bay_id, booked_period)
            VALUES (?, tstzrange(?::timestamptz, ?::timestamptz, '[)'))
            """)) {
            statement.setLong(1, bay);
            statement.setString(2, "2026-01-15T" + start + ":00Z");
            statement.setString(3, "2026-01-15T" + end + ":00Z");
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static void denyRuntime(String sql) throws SQLException {
        try (var runtime = database.runtime(DATABASE)) {
            runtime.setAutoCommit(false);
            try {
                var denied = assertThrows(SQLException.class, () -> execute(runtime, sql), sql);
                assertEquals("42501", denied.getSQLState(), sql);
            } finally {
                runtime.rollback();
            }
        }
    }

    private static void assertSqlState(String expected, SqlOperation operation) {
        assertEquals(expected, assertThrows(SQLException.class, operation::run).getSQLState());
    }

    private static int execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
            return statement.getUpdateCount();
        }
    }

    private static String one(Connection connection, String sql) throws SQLException {
        var rows = strings(connection, sql);
        assertEquals(1, rows.size(), sql);
        return rows.getFirst();
    }

    private static List<String> strings(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            var rows = new ArrayList<String>();
            while (result.next()) {
                rows.add(result.getString(1));
            }
            return rows;
        }
    }

    @FunctionalInterface
    private interface SqlOperation {
        void run() throws SQLException;
    }

}
