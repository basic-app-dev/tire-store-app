package com.tirestore.automotiveproduct.database;

import com.tirestore.product.AutomotiveProductApplication;

import jakarta.persistence.Entity;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.tool.schema.spi.SchemaManagementException;

import org.junit.jupiter.api.Test;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class PersistenceConfigurationTests
        extends DatabaseTestSupport {

    private ConfigurableApplicationContext startProductionContext() {

        return new SpringApplicationBuilder(
                AutomotiveProductApplication.class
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
                        "--AUTOMOTIVE_PRODUCT_DB_URL=" + jdbcUrl(),
                        "--AUTOMOTIVE_PRODUCT_DB_USERNAME=" + RUNTIME_USER,
                        "--AUTOMOTIVE_PRODUCT_APP_PASSWORD=" + RUNTIME_PASSWORD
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
                                                            .addAnnotatedClass(
                                                                    ValidationTestEntity.class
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

        try (
                ConfigurableApplicationContext context =
                        startProductionContext()
        ) {

            assertTrue(context.isActive());

            assertNull(
                    context.getEnvironment().getProperty(
                            "AUTOMOTIVE_PRODUCT_MIGRATOR_USERNAME"
                    )
            );

            assertNull(
                    context.getEnvironment().getProperty(
                            "AUTOMOTIVE_PRODUCT_MIGRATOR_PASSWORD"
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

        assertTableDoesNotExist(
                MIGRATION_SCHEMA + ".flyway_schema_history"
        );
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

    @Entity(name = "ValidationTestEntity")
    @Table(
            name = "hibernate_validation_test",
            schema = "automotive_product"
    )
    public static class ValidationTestEntity {

        @Id
        private Long id;

        protected ValidationTestEntity() {
        }
    }
}