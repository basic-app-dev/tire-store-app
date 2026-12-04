
package com.tirestore.identityaccess;

import com.tirestore.identitydatabase.DatabaseTestSupport;

import org.junit.jupiter.api.Test;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import javax.sql.DataSource;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

class IdentityAccessApplicationTests
        extends DatabaseTestSupport {

    @Test
    void invalidMigrationPreventsStartup() throws Exception {
        try (Connection connection = adminConnection()) {
            execute(connection, "CREATE SCHEMA invalid_migration_test");
            execute(connection, "GRANT USAGE, CREATE ON SCHEMA invalid_migration_test TO identity_access_migrator");
        }
        Exception failure = assertThrows(Exception.class, () -> {
            try (ConfigurableApplicationContext ignored = new SpringApplicationBuilder(
                    IdentityAccessApplication.class)
                    .web(WebApplicationType.NONE)
                    .registerShutdownHook(false)
                    .run(
                        "--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=" + RUNTIME_USER,
                        "--spring.datasource.password=" + RUNTIME_PASSWORD,
                        "--spring.flyway.url=" + jdbcUrl(),
                        "--spring.flyway.user=" + MIGRATOR_USER,
                        "--spring.flyway.password=" + MIGRATOR_PASSWORD,
                        "--spring.flyway.default-schema=invalid_migration_test",
                        "--spring.flyway.schemas=invalid_migration_test,identity_access",
                        "--spring.flyway.locations=classpath:db/invalid-migration")) {
                fail("Invalid migration must prevent startup");
            }
        });
        Throwable cause = failure;
        while (cause != null && !(cause instanceof org.flywaydb.core.api.FlywayException)) {
            cause = cause.getCause();
        }
        assertNotNull(cause, "Failure must originate from Flyway");
        while (cause != null && !(cause instanceof java.sql.SQLException)) {
            cause = cause.getCause();
        }
        assertNotNull(cause, "Failure must include PostgreSQL syntax rejection");
        assertEquals("42601", ((java.sql.SQLException) cause).getSQLState());
    }

    @Test
    void contextLoads() throws Exception {

        try (
                ConfigurableApplicationContext context =
                        new SpringApplicationBuilder(
                                IdentityAccessApplication.class
                        )
                                .web(WebApplicationType.NONE)
                                .run(
                                        "--spring.datasource.url="
                                                + jdbcUrl(),

                                        "--spring.datasource.username="
                                                + RUNTIME_USER,

                                        "--spring.datasource.password="
                                                + RUNTIME_PASSWORD,

                                        "--spring.flyway.enabled=true",

                                        "--spring.flyway.url="
                                                + jdbcUrl(),

                                        "--spring.flyway.user="
                                                + MIGRATOR_USER,

                                        "--spring.flyway.password="
                                                + MIGRATOR_PASSWORD,

                                        "--spring.jpa.hibernate.ddl-auto=validate"
                                )
        ) {

            assertTrue(
                    context.isActive(),
                    "Application context must be active"
            );

            DataSource dataSource =
                    context.getBean(DataSource.class);

            assertNotNull(dataSource);
            assertNotNull(context.getBean(org.springframework.jdbc.core.simple.JdbcClient.class));

            try (
                    Connection connection =
                            dataSource.getConnection()
            ) {

                assertTrue(connection.isValid(5));
                assertEquals("identity_access, pg_catalog", queryString(connection, "SHOW search_path"));

                assertEquals(
                        DATABASE,
                        queryString(
                                connection,
                                "SELECT current_database()"
                        )
                );

                assertEquals(
                        RUNTIME_USER,
                        queryString(
                                connection,
                                "SELECT current_user"
                        )
                );
            }
        }
    }
}
