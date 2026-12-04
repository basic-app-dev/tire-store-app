
package com.tirestore.automotiveoperations.database;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
public abstract class DatabaseTestSupport {

    protected static final String POSTGRES_IMAGE =
            "imresamu/postgis:16-3.6.1-bookworm";

    protected static final String DATABASE =
            "automotive_operations_db";

    protected static final String APPLICATION_SCHEMA =
            "automotive_operations";

    protected static final String MIGRATION_SCHEMA =
            "flyway_metadata";

    protected static final String ADMIN_USER =
            "postgres";

    protected static final String MIGRATOR_USER =
            "automotive_operations_migrator";

    protected static final String RUNTIME_USER =
            "automotive_operations_app";

    protected static final String ADMIN_PASSWORD =
            UUID.randomUUID().toString();

    protected static final String MIGRATOR_PASSWORD =
            UUID.randomUUID().toString();

    protected static final String RUNTIME_PASSWORD =
            UUID.randomUUID().toString();

    protected static final String INSUFFICIENT_PRIVILEGE =
            "42501";

    protected PostgreSQLContainer postgres;

    @BeforeAll
    protected void startDatabase() throws Exception {

        postgres = new PostgreSQLContainer(
                DockerImageName.parse(POSTGRES_IMAGE)
                        .asCompatibleSubstituteFor("postgres")
        )
                .withDatabaseName("postgres")
                .withUsername(ADMIN_USER)
                .withPassword(ADMIN_PASSWORD)
                .withTmpFs(Map.of(
                        "/docker-entrypoint-initdb.d", "rw"
                ))
                .withStartupTimeout(Duration.ofMinutes(2))
                .withReuse(false);

        try {

            postgres.start();

            provisionDatabase();

        } catch (Exception | Error exception) {

            try {
                postgres.stop();
            } catch (Exception | Error cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            throw exception;
        }
    }

    @AfterAll
    protected void stopDatabase() {

        if (postgres != null) {
            postgres.stop();
        }
    }

    protected void provisionDatabase() throws Exception {

        assertNotNull(postgres);
        assertTrue(postgres.isRunning());

        Path provisioner = Path.of(
                "../../../infra/postgre-provisioner"
        ).toAbsolutePath().normalize();

        if (!Files.isRegularFile(
                provisioner.resolve("playbooks/provision.yml")
        )) {
            throw new IllegalStateException(
                    "Ansible provisioner not found: " + provisioner
            );
        }

        ProcessBuilder builder = new ProcessBuilder(
                "ansible-playbook",
                "playbooks/provision.yml",
                "-e",
                "service=automotive-operations",
                "-e",
                "postgres_host=" + postgres.getHost(),
                "-e",
                "postgres_port=" + postgres.getMappedPort(5432),
                "-e",
                "postgres_admin_database=postgres"
        );

        builder.directory(provisioner.toFile());

        Map<String, String> environment =
                builder.environment();

        environment.keySet().removeIf(
                key -> key.startsWith("POSTGRES_")
                        || key.startsWith("PG")
                        || key.startsWith("ANSIBLE_")
                        || key.startsWith("AUTOMOTIVE_OPERATIONS_")
        );

        environment.put(
                "ANSIBLE_CONFIG",
                provisioner.resolve("ansible.cfg").toString()
        );

        environment.put("POSTGRES_USER", ADMIN_USER);

        environment.put("POSTGRES_PASSWORD", ADMIN_PASSWORD);

        environment.put(
                "POSTGRES_HOST",
                postgres.getHost()
        );

        environment.put(
                "POSTGRES_PORT",
                String.valueOf(postgres.getMappedPort(5432))
        );

        environment.put(
                "AUTOMOTIVE_OPERATIONS_MIGRATOR_PASSWORD",
                MIGRATOR_PASSWORD
        );

        environment.put(
                "AUTOMOTIVE_OPERATIONS_APP_PASSWORD",
                RUNTIME_PASSWORD
        );

        builder.inheritIO();

        Process process = builder.start();

        try {

            boolean completed = process.waitFor(
                    5,
                    TimeUnit.MINUTES
            );

            if (!completed) {

                throw new IllegalStateException(
                        "Database provisioning timed out"
                );
            }

            assertEquals(
                    0,
                    process.exitValue(),
                    "Ansible database provisioning failed"
            );

        } finally {

            if (process.isAlive()) {

                process.descendants().forEach(
                        ProcessHandle::destroyForcibly
                );

                process.destroyForcibly();
            }
        }
    }

    protected String jdbcUrl(String database) {

        return "jdbc:postgresql://%s:%d/%s"
                .formatted(
                        postgres.getHost(),
                        postgres.getMappedPort(5432),
                        database
                );
    }

    protected String jdbcUrl() {

        return jdbcUrl(DATABASE);
    }

    protected Connection adminConnection()
            throws SQLException {

        return adminConnection(DATABASE);
    }

    protected Connection adminConnection(String database)
            throws SQLException {

        return DriverManager.getConnection(
                jdbcUrl(database),
                ADMIN_USER,
                ADMIN_PASSWORD
        );
    }

    protected Connection migratorConnection()
            throws SQLException {

        return migratorConnection(DATABASE);
    }

    protected Connection migratorConnection(String database)
            throws SQLException {

        return DriverManager.getConnection(
                jdbcUrl(database),
                MIGRATOR_USER,
                MIGRATOR_PASSWORD
        );
    }

    protected Connection runtimeConnection()
            throws SQLException {

        return runtimeConnection(DATABASE);
    }

    protected Connection runtimeConnection(String database)
            throws SQLException {

        return DriverManager.getConnection(
                jdbcUrl(database),
                RUNTIME_USER,
                RUNTIME_PASSWORD
        );
    }

    protected void execute(
            Connection connection,
            String sql
    ) throws SQLException {

        try (Statement statement = connection.createStatement()) {

            statement.execute(sql);
        }
    }

    protected int update(
            Connection connection,
            String sql
    ) throws SQLException {

        try (Statement statement = connection.createStatement()) {

            return statement.executeUpdate(sql);
        }
    }

    protected String queryString(
            Connection connection,
            String sql
    ) throws SQLException {

        try (
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)
        ) {

            assertTrue(result.next(), "Expected a result row");

            return result.getString(1);
        }
    }

    protected long queryLong(
            Connection connection,
            String sql
    ) throws SQLException {

        try (
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)
        ) {

            assertTrue(result.next(), "Expected a result row");

            long value = result.getLong(1);

            assertFalse(result.wasNull());

            return value;
        }
    }

    protected boolean queryBoolean(
            Connection connection,
            String sql
    ) throws SQLException {

        try (
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)
        ) {

            assertTrue(result.next(), "Expected a result row");

            boolean value = result.getBoolean(1);

            assertFalse(result.wasNull());

            return value;
        }
    }

    protected void assertPermissionDenied(
            SqlOperation operation
    ) {

        SQLException exception = assertThrows(
                SQLException.class,
                operation::execute
        );

        assertEquals(
                INSUFFICIENT_PRIVILEGE,
                exception.getSQLState(),
                "Operation must fail because of insufficient privileges"
        );
    }

    @FunctionalInterface
    protected interface SqlOperation {

        void execute() throws SQLException;
    }
}
