package com.tirestore.identityaccess.database;

import com.tirestore.identityaccess.IdentityAccessApplication;

import jakarta.persistence.EntityManagerFactory;

import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.tool.schema.spi.SchemaManagementException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class PersistenceConfigurationTests
        extends DatabaseTestSupport {

    @BeforeAll
    void prepareProductionSchemaWithoutFlywayHistory() throws SQLException {
        // Prepare the mapped tables externally with the actual migration SQL.
        // Keeping history absent lets the production test verify that startup does not create it.
        ResourceDatabasePopulator schema = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1__create_customer_and_employee_tables.sql"),
                new ClassPathResource("db/migration/V2__create_employee_authorization_tables.sql"),
                new ClassPathResource("db/migration/V3__create_employee_provisioning_attempts.sql")
        );
        try (Connection migrator = migratorConnection()) {
            schema.populate(migrator);
        }
    }

    private ConfigurableApplicationContext startProductionContext() {

        return new SpringApplicationBuilder(
                IdentityAccessApplication.class
        )
                .web(WebApplicationType.NONE)
                .profiles("prod")
                .registerShutdownHook(false)
                .initializers(context -> {

                    // Do not inherit development database credentials.

                    context.getEnvironment()
                            .getPropertySources()
                            .remove(
                                    StandardEnvironment
                                            .SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
                            );

                    context.getEnvironment()
                            .getPropertySources()
                            .remove(
                                    StandardEnvironment
                                            .SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME
                            );
                })
                .run(
                        "--IDENTITY_ACCESS_DB_URL=" + jdbcUrl(),
                        "--IDENTITY_ACCESS_DB_USERNAME=" + RUNTIME_USER,
                        "--IDENTITY_ACCESS_APP_PASSWORD=" + RUNTIME_PASSWORD
                );
    }

    // Scenario 11: Hibernate must use validation.

    @Test
    void hibernateUsesValidateMode() {

        try (
                ConfigurableApplicationContext context =
                        startProductionContext()
        ) {

            assertEquals(
                    "validate",
                    context.getEnvironment().getProperty(
                            "spring.jpa.hibernate.ddl-auto"
                    )
            );

            EntityManagerFactory entityManagerFactory =
                    context.getBean(EntityManagerFactory.class);

            assertEquals(
                    "validate",
                    String.valueOf(
                            entityManagerFactory
                                    .getProperties()
                                    .get("hibernate.hbm2ddl.auto")
                    )
            );

            assertEquals(
                    APPLICATION_SCHEMA,
                    entityManagerFactory
                            .getProperties()
                            .get("hibernate.default_schema")
            );
        }
    }

    @Test
    void hibernateValidationDoesNotCreateMissingTable()
            throws SQLException {

        String table =
                APPLICATION_SCHEMA + ".hibernate_validation_test";

        try (
                ConfigurableApplicationContext context =
                        startProductionContext()
        ) {

            EntityManagerFactory entityManagerFactory =
                    context.getBean(EntityManagerFactory.class);

            Object ddlMode = entityManagerFactory
                    .getProperties()
                    .get("hibernate.hbm2ddl.auto");

            assertEquals(
                    "validate",
                    String.valueOf(ddlMode)
            );

            assertTableDoesNotExist(table);

            StandardServiceRegistry registry =
                    new StandardServiceRegistryBuilder()
                            .applySetting(
                                    "hibernate.connection.url",
                                    jdbcUrl()
                            )
                            .applySetting(
                                    "hibernate.connection.username",
                                    RUNTIME_USER
                            )
                            .applySetting(
                                    "hibernate.connection.password",
                                    RUNTIME_PASSWORD
                            )
                            .applySetting(
                                    "hibernate.connection.driver_class",
                                    "org.postgresql.Driver"
                            )
                            .applySetting(
                                    "hibernate.hbm2ddl.auto",
                                    ddlMode
                            )
                            .build();

            try {

                SchemaManagementException exception =
                        assertThrows(
                                SchemaManagementException.class,
                                () -> {

                                    try (
                                            var sessionFactory =
                                                    new MetadataSources(registry)
                                                            .addInputStream(
                                                                    new java.io.ByteArrayInputStream(
                                                                            VALIDATION_MAPPING.getBytes(
                                                                                    java.nio.charset.StandardCharsets.UTF_8
                                                                            )
                                                                    )
                                                            )
                                                            .buildMetadata()
                                                            .buildSessionFactory()
                                    ) {
                                        // Missing table must prevent startup.
                                    }
                                }
                        );

                assertTrue(
                        exception.getMessage()
                                .contains("hibernate_validation_test")
                );

            } finally {

                StandardServiceRegistryBuilder.destroy(registry);
            }

            assertTableDoesNotExist(table);
        }
    }

    // Scenario 12: Production runtime profile.

    @Test
    void productionProfileDisablesFlyway() {

        try (
                ConfigurableApplicationContext context =
                        startProductionContext()
        ) {

            assertEquals(
                    Boolean.FALSE,
                    context.getEnvironment().getProperty(
                            "spring.flyway.enabled",
                            Boolean.class
                    )
            );

            assertTrue(
                    context.getBeansOfType(
                            org.flywaydb.core.Flyway.class
                    ).isEmpty()
            );
        }
    }

    @Test
    void productionStartsWithoutMigrationCredentials()
            throws SQLException {

        String historyTable = MIGRATION_SCHEMA + ".flyway_schema_history";
        assertTableDoesNotExist(historyTable);

        try (
                ConfigurableApplicationContext context =
                        startProductionContext()
        ) {

            assertTrue(context.isActive());

            assertNull(
                    context.getEnvironment().getProperty(
                            "IDENTITY_ACCESS_MIGRATOR_USERNAME"
                    )
            );

            assertNull(
                    context.getEnvironment().getProperty(
                            "IDENTITY_ACCESS_MIGRATOR_PASSWORD"
                    )
            );

            DataSource dataSource =
                    context.getBean(DataSource.class);

            try (
                    Connection connection =
                            dataSource.getConnection()
            ) {

                assertTrue(connection.isValid(5));

                assertEquals(
                        RUNTIME_USER,
                        queryString(
                                connection,
                                "SELECT current_user"
                        )
                );

                assertEquals(
                        DATABASE,
                        queryString(
                                connection,
                                "SELECT current_database()"
                        )
                );
            }
        }

        // Production must not initialize Flyway history.

        assertTableDoesNotExist(historyTable);
    }

    private void assertTableDoesNotExist(
            String qualifiedTable
    ) throws SQLException {

        try (Connection connection = adminConnection()) {

            assertTrue(
                    queryBoolean(
                            connection,
                            """
                            SELECT to_regclass('%s') IS NULL
                            """.formatted(qualifiedTable)
                    )
            );
        }
    }

    // Register this fixture only in the explicit validation test. An annotated
    // entity here would otherwise be discovered by the application's package scan.
    private static final String VALIDATION_MAPPING = """
            <entity-mappings xmlns="https://jakarta.ee/xml/ns/persistence/orm" version="3.2">
                <entity class="com.tirestore.identityaccess.database.PersistenceConfigurationTests$ValidationTestEntity"
                        name="ValidationTestEntity" access="FIELD">
                    <table name="hibernate_validation_test" schema="identity_access"/>
                    <attributes><id name="id"/></attributes>
                </entity>
            </entity-mappings>
            """;

    public static class ValidationTestEntity {

        private Long id;

        protected ValidationTestEntity() {
        }
    }
}
