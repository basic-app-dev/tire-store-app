
package com.tirestore.operations;

import com.tirestore.automotiveoperations.database.DatabaseTestSupport;

import org.junit.jupiter.api.Test;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import javax.sql.DataSource;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

class AutomotiveOperationsApplicationTests
        extends DatabaseTestSupport {

    @Test
    void contextLoads() throws Exception {

        try (
                ConfigurableApplicationContext context =
                        new SpringApplicationBuilder(
                                AutomotiveOperationsApplication.class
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

            try (
                    Connection connection =
                            dataSource.getConnection()
            ) {

                assertTrue(connection.isValid(5));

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
