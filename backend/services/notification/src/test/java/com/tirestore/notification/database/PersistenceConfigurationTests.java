package com.tirestore.notification.database;

import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceConfigurationTests {
	private static final String HISTORY_TABLE = "flyway_metadata.flyway_schema_history";
	private static final String PENDING_TABLE = "notification.persistence_pending_probe";
	private static final String VALIDATION_TABLE = "notification.hibernate_validation_probe";

	// Register the mapping explicitly so the application never scans the probe as an entity.
	private static final String VALIDATION_MAPPING = """
			<entity-mappings xmlns="https://jakarta.ee/xml/ns/persistence/orm" version="3.2">
			    <entity class="com.tirestore.notification.database.PersistenceConfigurationTests$ValidationEntity"
			            name="NotificationValidationEntity" access="FIELD">
			        <table name="hibernate_validation_probe" schema="notification"/>
			        <attributes><id name="id"/></attributes>
			    </entity>
			</entity-mappings>
			""";

	@Test
	void hibernateUsesValidateMode() throws Exception {
		try (var database = DatabaseTestSupport.start();
				var context = database.startProductionContext()) {
			var properties = context.getBean(EntityManagerFactory.class).getProperties();
			assertEquals("validate", context.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto"));
			assertEquals("validate", properties.get("hibernate.hbm2ddl.auto"));
			assertEquals("notification", properties.get("hibernate.default_schema"));
		}
	}

	@Test
	void hibernateValidationDoesNotCreateMissingTable() throws Exception {
		try (var database = DatabaseTestSupport.start();
				var context = database.startProductionContext()) {
			var ddlMode = context.getBean(EntityManagerFactory.class).getProperties().get("hibernate.hbm2ddl.auto");
			assertEquals("validate", ddlMode);
			assertTableAbsent(database, VALIDATION_TABLE);

			var registry = new StandardServiceRegistryBuilder()
					.applySetting("hibernate.connection.datasource", context.getBean(DataSource.class))
					.applySetting("hibernate.hbm2ddl.auto", ddlMode)
					.build();
			try {
				var exception = assertThrows(SchemaManagementException.class, () -> {
					try (var mapping = new ByteArrayInputStream(VALIDATION_MAPPING.getBytes(StandardCharsets.UTF_8));
							var sessionFactory = new MetadataSources(registry).addInputStream(mapping)
									.buildMetadata().buildSessionFactory()) {
						// A missing mapped table must prevent the session factory from starting.
					}
				});
				assertTrue(exception.getMessage().contains("missing table"));
				assertTrue(exception.getMessage().contains("hibernate_validation_probe"));
			} finally {
				StandardServiceRegistryBuilder.destroy(registry);
			}

			assertTableAbsent(database, VALIDATION_TABLE);
		}
	}

	@Test
	void productionStartsWithoutFlywayOnFreshDatabase() throws Exception {
		try (var database = DatabaseTestSupport.start()) {
			assertTableAbsent(database, HISTORY_TABLE);
			try (var context = database.startProductionContext()) {
				assertProductionRuntime(database, context);
				assertTableAbsent(database, HISTORY_TABLE);
				assertTableAbsent(database, PENDING_TABLE);
			}
		}
	}

	@Test
	void productionLeavesExistingHistoryAndPendingMigrationUntouched() throws Exception {
		try (var database = DatabaseTestSupport.start()) {
			try (var development = database.startDevelopmentContext(false)) {
				assertEquals(1, development.getBean(Flyway.class).info().applied().length);
				assertEquals("1", development.getBean(Flyway.class).info().current().getVersion().getVersion());
			}
			assertTableAbsent(database, PENDING_TABLE);
			String historyQuery = """
					SELECT jsonb_agg(to_jsonb(history) ORDER BY installed_rank)::text
					FROM flyway_metadata.flyway_schema_history history
					""";
			String originalHistory = database.queryAsAdmin(historyQuery);
			try (var production = database.startProductionContext()) {
				assertProductionRuntime(database, production);
				assertTableAbsent(database, PENDING_TABLE);
				assertEquals(originalHistory, database.queryAsAdmin(historyQuery));
			}
		}
	}

	private static void assertProductionRuntime(DatabaseTestSupport database, ConfigurableApplicationContext context)
			throws Exception {
		assertTrue(context.isActive());
		var environment = context.getEnvironment();
		assertTrue(environment.matchesProfiles("prod"));
		assertNull(environment.getProperty("NOTIFICATION_MIGRATOR_USERNAME"));
		assertNull(environment.getProperty("NOTIFICATION_MIGRATOR_PASSWORD"));
		assertEquals(Boolean.FALSE, environment.getProperty("spring.flyway.enabled", Boolean.class));
		assertTrue(context.getBeansOfType(Flyway.class).isEmpty());
		assertTrue(context.getBeansOfType(FlywayMigrationInitializer.class).isEmpty());
		database.assertRuntimeDataSource(context);
	}

	private static void assertTableAbsent(DatabaseTestSupport database, String qualifiedTable) throws Exception {
		assertNull(database.queryAsAdmin("SELECT to_regclass('%s')::text".formatted(qualifiedTable)), qualifiedTable);
	}

	public static class ValidationEntity {
		private Long id;

		protected ValidationEntity() {
		}
	}
}
