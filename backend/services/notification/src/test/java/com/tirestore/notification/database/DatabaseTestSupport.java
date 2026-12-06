package com.tirestore.notification.database;

import com.tirestore.notification.NotificationApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class DatabaseTestSupport implements AutoCloseable {
	private static final String IMAGE = "imresamu/postgis:16-3.6.1-bookworm";
	private static final String ADMIN = "postgres";
	private static final String DATABASE = "notification_db";
	private static final String MIGRATOR = "notification_migrator";
	private static final String RUNTIME = "notification_app";
	private static final String MIGRATOR_USERNAME_KEY = "NOTIFICATION_MIGRATOR_USERNAME";
	private static final String MIGRATOR_PASSWORD_KEY = "NOTIFICATION_MIGRATOR_PASSWORD";
	private static final String RUNTIME_PASSWORD_KEY = "NOTIFICATION_APP_PASSWORD";
	private static final String INITIAL_MIGRATION = "classpath:db/notification-test-migration/initial";
	private static final String PENDING_MIGRATION = "classpath:db/notification-test-migration/pending";

	private final String adminPassword = UUID.randomUUID().toString();
	private final String migratorPassword = UUID.randomUUID().toString();
	private final String runtimePassword = UUID.randomUUID().toString();
	private final PostgreSQLContainer postgres = new PostgreSQLContainer(
			DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
			.withDatabaseName(ADMIN)
			.withUsername(ADMIN)
			.withPassword(adminPassword)
			.withTmpFs(Map.of("/docker-entrypoint-initdb.d", "rw"))
			.withStartupTimeout(Duration.ofMinutes(2))
			.withReuse(false);
	private final String host = postgres.getHost();

	private DatabaseTestSupport() {
		if (!List.of("localhost", "127.0.0.1", "::1").contains(host)) {
			throw new IllegalStateException("Notification database tests require a local Docker endpoint");
		}
	}

	public static DatabaseTestSupport start() throws IOException, InterruptedException {
		Path provisioner = Path.of("../../../infra/postgre-provisioner").toAbsolutePath().normalize();
		if (!Files.isRegularFile(provisioner.resolve("databases/notification.yml"))
				|| !Files.isRegularFile(provisioner.resolve("playbooks/provision.yml"))) {
			throw new IllegalStateException("Notification database tests require the TIRE-166 Ansible provisioner at "
					+ provisioner);
		}

		var database = new DatabaseTestSupport();
		try {
			database.postgres.start();
			database.provision(provisioner);
			return database;
		} catch (IOException | InterruptedException | RuntimeException | Error failure) {
			try {
				database.close();
			} catch (RuntimeException | Error cleanupFailure) {
				failure.addSuppressed(cleanupFailure);
			}
			throw failure;
		}
	}

	private void provision(Path directory) throws IOException, InterruptedException {
		boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
		var command = new ArrayList<String>();
		if (windows) {
			command.addAll(List.of("wsl.exe", "--cd", directory.toString(), "--"));
		}
		// Keep a timeout inside WSL as well as a bounded wait in the JVM.
		command.addAll(List.of("timeout", "--kill-after=10s", "300s", "ansible-playbook",
				"playbooks/provision.yml", "-e", "service=notification",
				"-e", "postgres_host=" + host, "-e", "postgres_port=" + postgres.getMappedPort(5432),
				"-e", "postgres_admin_database=postgres"));

		var builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
		var environment = builder.environment();
		environment.keySet().removeIf(key -> {
			String name = key.toUpperCase(Locale.ROOT);
			return name.startsWith("PG") || name.startsWith("POSTGRES_") || name.startsWith("ANSIBLE_")
					|| name.startsWith("NOTIFICATION_") || name.equals("WSLENV");
		});
		var provisionerEnvironment = Map.of(
				"ANSIBLE_CONFIG", "ansible.cfg",
				"ANSIBLE_NOCOLOR", "1",
				"POSTGRES_USER", ADMIN,
				"POSTGRES_PASSWORD", adminPassword,
				MIGRATOR_PASSWORD_KEY, migratorPassword,
				RUNTIME_PASSWORD_KEY, runtimePassword);
		environment.putAll(provisionerEnvironment);
		if (windows) {
			environment.put("WSLENV", String.join("/u:", provisionerEnvironment.keySet()) + "/u");
		}

		Path log = Files.createTempFile("notification-provision-", ".log");
		try {
			Process process = builder.redirectOutput(log.toFile()).start();
			try {
				if (!process.waitFor(320, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Ansible provisioning timed out");
				}
				if (process.exitValue() != 0) {
					String output = Files.readString(log)
							.replace(adminPassword, "[redacted]")
							.replace(migratorPassword, "[redacted]")
							.replace(runtimePassword, "[redacted]");
					throw new IllegalStateException("Ansible provisioning failed (" + process.exitValue() + ")\n" + output);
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

	public ConfigurableApplicationContext startDevelopmentContext(boolean includePendingMigration) {
		return startContext(false, includePendingMigration);
	}

	ConfigurableApplicationContext startProductionContext() {
		return startContext(true, true);
	}

	private ConfigurableApplicationContext startContext(boolean production, boolean includePendingMigration) {
		var properties = new HashMap<String, Object>(Map.of(
				"spring.config.location", "classpath:/application.yml",
				"spring.flyway.locations", includePendingMigration
						? INITIAL_MIGRATION + "," + PENDING_MIGRATION : INITIAL_MIGRATION,
				"NOTIFICATION_DB_URL", jdbcUrl(),
				"NOTIFICATION_DB_USERNAME", RUNTIME,
				RUNTIME_PASSWORD_KEY, runtimePassword));
		var environment = new StandardEnvironment();
		var propertySources = environment.getPropertySources();
		propertySources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
				new MapPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of()));
		propertySources.replace(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
				new MapPropertySource(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, Map.of()));
		if (production) {
			environment.setActiveProfiles("prod");
		} else {
			properties.put(MIGRATOR_USERNAME_KEY, MIGRATOR);
			properties.put(MIGRATOR_PASSWORD_KEY, migratorPassword);
		}
		propertySources.addFirst(new MapPropertySource("notificationDatabaseTest", properties));

		return new SpringApplicationBuilder(NotificationApplication.class)
				.environment(environment)
				.web(WebApplicationType.NONE)
				.registerShutdownHook(false)
				.run();
	}

	public void assertRuntimeDataSource(ConfigurableApplicationContext context) throws SQLException {
		try (var connection = context.getBean(DataSource.class).getConnection();
				var statement = connection.createStatement();
				var result = statement.executeQuery("SELECT current_user, current_database(), current_schema()")) {
			assertTrue(connection.isValid(5));
			assertEquals(jdbcUrl(), connection.getMetaData().getURL());
			assertTrue(result.next());
			assertEquals(RUNTIME, result.getString(1));
			assertEquals(DATABASE, result.getString(2));
			assertEquals("notification", result.getString(3));
		}
	}

	public String queryAsAdmin(String sql) throws SQLException {
		try (var connection = DriverManager.getConnection(jdbcUrl(), ADMIN, adminPassword);
				var statement = connection.createStatement();
				var result = statement.executeQuery(sql)) {
			assertTrue(result.next());
			return result.getString(1);
		}
	}

	private String jdbcUrl() {
		String jdbcHost = host.equals("::1") ? "[::1]" : host;
		return "jdbc:postgresql://%s:%d/%s?connectTimeout=5"
				.formatted(jdbcHost, postgres.getMappedPort(5432), DATABASE);
	}

	@Override
	public void close() {
		postgres.stop();
	}
}
