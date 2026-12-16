package com.tirestore.database.support;

import com.tirestore.database.config.DatabaseTestConfig;
import com.tirestore.database.config.ServiceConfigLoader;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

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

    protected static final String ADMIN_USER = "postgres";

    protected static final String INSUFFICIENT_PRIVILEGE =
            "42501";

    protected DatabaseTestConfig config;

    protected String adminPassword;

    protected String migratorPassword;

    protected String runtimePassword;

    protected PostgreSQLContainer postgres;

    @BeforeAll
    protected void startDatabase() throws Exception {

        config = ServiceConfigLoader.loadSelectedService();

        adminPassword = UUID.randomUUID().toString();

        migratorPassword = UUID.randomUUID().toString();

        runtimePassword = UUID.randomUUID().toString();

        postgres = new PostgreSQLContainer(
                DockerImageName.parse(POSTGRES_IMAGE)
                        .asCompatibleSubstituteFor("postgres")
        )
                .withDatabaseName("postgres")
                .withUsername(ADMIN_USER)
                .withPassword(adminPassword)
                .withTmpFs(
                        Map.of(
                                "/docker-entrypoint-initdb.d",
                                "rw"
                        )
                )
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

        Path provisioner =
                ServiceConfigLoader.provisionerDirectory();

        ProcessBuilder builder = new ProcessBuilder(
                "ansible-playbook",
                "playbooks/provision.yml",

                "-e",
                "service=" + config.serviceName(),

                "-e",
                "postgres_host=" + postgres.getHost(),

                "-e",
                "postgres_port="
                        + postgres.getMappedPort(5432),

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
        );

        environment.put(
                "ANSIBLE_CONFIG",
                provisioner.resolve("ansible.cfg").toString()
        );

        environment.put(
                "POSTGRES_USER",
                ADMIN_USER
        );

        environment.put(
                "POSTGRES_PASSWORD",
                adminPassword
        );

        environment.put(
                "POSTGRES_HOST",
                postgres.getHost()
        );

        environment.put(
                "POSTGRES_PORT",
                String.valueOf(postgres.getMappedPort(5432))
        );

        environment.put(
                config.migratorPasswordEnv(),
                migratorPassword
        );

        environment.put(
                config.runtimePasswordEnv(),
                runtimePassword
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

                process.descendants()
                        .forEach(ProcessHandle::destroyForcibly);

                process.destroyForcibly();
            }
        }
    }

    protected String jdbcUrl(String database) {

        return "jdbc:postgresql://%s:%d/%s".formatted(
                postgres.getHost(),
                postgres.getMappedPort(5432),
                database
        );
    }

    protected String jdbcUrl() {

        return jdbcUrl(config.databaseName());
    }

    protected String applicationTable(String table) {

        return qualifiedName(
                config.applicationSchema(),
                table
        );
    }

    protected String migrationTable(String table) {

        return qualifiedName(
                config.migrationSchema(),
                table
        );
    }

    private String qualifiedName(
            String schema,
            String table
    ) {

        return quoteIdentifier(schema)
                + "."
                + quoteIdentifier(table);
    }

    private String quoteIdentifier(String identifier) {

        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    protected Connection adminConnection()
            throws SQLException {

        return adminConnection(config.databaseName());
    }

    protected Connection adminConnection(String database)
            throws SQLException {

        return DriverManager.getConnection(
                jdbcUrl(database),
                ADMIN_USER,
                adminPassword
        );
    }

    protected Connection migratorConnection()
            throws SQLException {

        return migratorConnection(config.databaseName());
    }

    protected Connection migratorConnection(String database)
            throws SQLException {

        return DriverManager.getConnection(
                jdbcUrl(database),
                config.migratorUsername(),
                migratorPassword
        );
    }

    protected Connection runtimeConnection()
            throws SQLException {

        return runtimeConnection(config.databaseName());
    }

    protected Connection runtimeConnection(String database)
            throws SQLException {

        return DriverManager.getConnection(
                jdbcUrl(database),
                config.runtimeUsername(),
                runtimePassword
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

            assertTrue(result.next());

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

            assertTrue(result.next());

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

            assertTrue(result.next());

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