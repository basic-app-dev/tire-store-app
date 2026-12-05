package com.tirestore.storemanagement;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class StoreManagementDatabase {
    static final String DATABASE = "store_management_db";
    static final String RUNTIME = "store_management_app";
    static final String MIGRATOR = "store_management_migrator";
    static final String ADMIN = "postgres";
    static final String PEER_DATABASE = "automotive_product_db";
    static final String PEER_RUNTIME = "automotive_product_app";

    private static final String IMAGE = "imresamu/postgis:16-3.6.1-bookworm";
    private static final String MIGRATOR_PASSWORD_KEY = "STORE_MANAGEMENT_MIGRATOR_PASSWORD";
    private static final String RUNTIME_PASSWORD_KEY = "STORE_MANAGEMENT_APP_PASSWORD";

    private final String adminPassword = UUID.randomUUID().toString();
    private final String migratorPassword = UUID.randomUUID().toString();
    private final String runtimePassword = UUID.randomUUID().toString();
    private final String peerMigratorPassword = UUID.randomUUID().toString();
    private final String peerRuntimePassword = UUID.randomUUID().toString();

    final PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("postgres")
            .withUsername(ADMIN)
            .withPassword(adminPassword)
            .withTmpFs(Map.of("/docker-entrypoint-initdb.d", "rw"))
            .withStartupTimeout(Duration.ofMinutes(2))
            .withReuse(false);

    void provisionStoreManagement() throws IOException, InterruptedException {
        provision("store-management", MIGRATOR_PASSWORD_KEY, migratorPassword, RUNTIME_PASSWORD_KEY, runtimePassword);
    }

    void provisionPeer() throws IOException, InterruptedException {
        provision("automotive-product", "AUTOMOTIVE_PRODUCT_MIGRATOR_PASSWORD", peerMigratorPassword,
                "AUTOMOTIVE_PRODUCT_APP_PASSWORD", peerRuntimePassword);
    }

    private void provision(String service, String migratorKey, String migrationSecret,
                           String runtimeKey, String runtimeSecret) throws IOException, InterruptedException {
        if (!postgres.isRunning()) {
            throw new IllegalStateException("Start the disposable PostgreSQL container before provisioning");
        }
        var directory = Path.of(System.getenv().getOrDefault("STORE_MANAGEMENT_TEST_PROVISIONER",
                "../../../infra/postgre-provisioner")).toAbsolutePath().normalize();
        var config = directory.resolve("databases/" + service + ".yml");
        if (!Files.isRegularFile(config) || Files.size(config) == 0) {
            throw new IllegalStateException("Missing provisioner database configuration for " + service
                    + " in " + directory + ". Set STORE_MANAGEMENT_TEST_PROVISIONER to the TIRE-151 provisioner directory.");
        }

        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        var command = new ArrayList<String>();
        if (windows) {
            command.add("wsl.exe");
            String distribution = System.getenv().getOrDefault("STORE_MANAGEMENT_TEST_WSL_DISTRO", "").strip();
            if (!distribution.isEmpty()) {
                command.addAll(List.of("--distribution", distribution));
            }
            command.addAll(List.of("--cd", directory.toString(), "--"));
        }
        command.addAll(List.of("ansible-playbook", "playbooks/provision.yml", "-e", "service=" + service,
                "-e", "postgres_host=" + postgres.getHost()));

        var processBuilder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
        var environment = processBuilder.environment();
        environment.keySet().removeIf(key -> {
            String name = key.toUpperCase(Locale.ROOT);
            return name.startsWith("PG") || name.startsWith("POSTGRES_") || name.startsWith("ANSIBLE_")
                    || name.startsWith("STORE_MANAGEMENT_") || name.startsWith("AUTOMOTIVE_PRODUCT_");
        });
        var provisionerEnvironment = Map.of(
                "ANSIBLE_CONFIG", "ansible.cfg",
                "ANSIBLE_NOCOLOR", "1",
                "POSTGRES_USER", ADMIN,
                "POSTGRES_PASSWORD", adminPassword,
                "POSTGRES_PORT", postgres.getMappedPort(5432).toString(),
                migratorKey, migrationSecret,
                runtimeKey, runtimeSecret);
        environment.putAll(provisionerEnvironment);
        if (windows) {
            environment.put("WSLENV", String.join("/u:", provisionerEnvironment.keySet()) + "/u");
        }

        var log = Files.createTempFile("store-management-provision-", ".log");
        try {
            var process = processBuilder.redirectOutput(log.toFile()).start();
            try {
                if (!process.waitFor(5, TimeUnit.MINUTES)) {
                    throw new IllegalStateException("Ansible provisioning timed out for " + service);
                }
                if (process.exitValue() != 0) {
                    String output = Files.readString(log)
                            .replace(adminPassword, "[redacted]")
                            .replace(migrationSecret, "[redacted]")
                            .replace(runtimeSecret, "[redacted]");
                    String hint = windows
                            ? " Ansible and the provisioner requirements must be installed in the default WSL distribution "
                                + "or the distribution selected by STORE_MANAGEMENT_TEST_WSL_DISTRO."
                            : " Ansible and the provisioner requirements must be installed on the test host.";
                    throw new IllegalStateException("Ansible provisioning failed for " + service + "." + hint + "\n" + output);
                }
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            }
        } finally {
            Files.deleteIfExists(log);
        }
    }

    ConfigurableApplicationContext startApplication(boolean production, String migrations) {
        var settings = new LinkedHashMap<String, Object>();
        settings.put("spring.config.location", "classpath:/");
        settings.put("spring.flyway.locations", migrations);
        settings.put("spring.main.banner-mode", "off");
        settings.put("server.port", 0);
        settings.put("STORE_MANAGEMENT_DB_URL", jdbcUrl(DATABASE));
        settings.put("STORE_MANAGEMENT_DB_USERNAME", RUNTIME);
        settings.put(RUNTIME_PASSWORD_KEY, runtimePassword);
        if (!production) {
            settings.put("STORE_MANAGEMENT_MIGRATOR_USERNAME", MIGRATOR);
            settings.put(MIGRATOR_PASSWORD_KEY, migratorPassword);
        }

        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("disposablePostgres", settings));
        return new SpringApplicationBuilder(StoreManagementApplication.class)
                .environment(environment)
                .profiles(production ? "prod" : "local")
                .web(production ? WebApplicationType.SERVLET : WebApplicationType.NONE)
                .run();
    }

    Connection admin() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(DATABASE), ADMIN, adminPassword);
    }

    Connection runtime(String database) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(database), RUNTIME, runtimePassword);
    }

    Connection peer() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(PEER_DATABASE), PEER_RUNTIME, peerRuntimePassword);
    }

    private String jdbcUrl(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(postgres.getHost(), postgres.getMappedPort(5432), database);
    }
}
