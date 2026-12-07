package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FlywayMigrationTests extends DatabaseTestSupport {

    private FluentConfiguration flywayConfiguration() {

        return Flyway.configure()

                .dataSource(
                        jdbcUrl(),
                        config.migratorUsername(),
                        migratorPassword
                )

                .locations(
                        "classpath:db/test-migration"
                )

                .defaultSchema(
                        config.migrationSchema()
                )

                .schemas(
                        config.migrationSchema(),
                        config.applicationSchema()
                )

                .placeholders(
                        Map.of(
                                "applicationSchema",
                                config.applicationSchema()
                        )
                )

                .table("flyway_schema_history")

                .createSchemas(false)

                .validateOnMigrate(true)

                .cleanDisabled(true)

                .baselineOnMigrate(false)

                .outOfOrder(false);
    }

    // Scenarios 2 and 7

    @Test
    void migrationsExecuteAndHistoryRemainsProtected()
            throws SQLException {

        Flyway initialMigration = flywayConfiguration()

                .target("1")

                .load();

        assertEquals(
                1,
                initialMigration.migrate().migrationsExecuted
        );

        initialMigration.validate();

        assertApplicationTableExists();

        assertHistoryProtected(1);

        Flyway subsequentMigration = flywayConfiguration()

                .load();

        assertEquals(
                1,
                subsequentMigration.migrate().migrationsExecuted
        );

        subsequentMigration.validate();

        assertSubsequentMigrationApplied();

        assertHistoryProtected(2);

        assertEquals(
                0,
                subsequentMigration.migrate().migrationsExecuted
        );

        assertHistoryProtected(2);
    }

    private void assertApplicationTableExists()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    1,
                    queryLong(
                            connection,
                            "SELECT COUNT(*) FROM "
                                    + applicationTable(
                                            "migration_test_records"
                                    )
                    )
            );
        }
    }

    private void assertSubsequentMigrationApplied()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    "migrated",
                    queryString(
                            connection,
                            """
                            SELECT description
                            FROM %s
                            WHERE id = 1
                            """.formatted(
                                    applicationTable(
                                            "migration_test_records"
                                    )
                            )
                    )
            );
        }
    }

    private void assertHistoryProtected(
            long expectedMigrations
    ) throws SQLException {

        String history = migrationTable(
                "flyway_schema_history"
        );

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            INSERT INTO %s (
                                installed_rank,
                                version,
                                description,
                                type,
                                script,
                                installed_by,
                                execution_time,
                                success
                            )
                            VALUES (
                                999,
                                '999',
                                'unauthorized',
                                'SQL',
                                'unauthorized.sql',
                                current_user,
                                0,
                                true
                            )
                            """.formatted(history)
                    )
            );

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            UPDATE %s
                            SET success = false
                            """.formatted(history)
                    )
            );

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "DELETE FROM " + history
                    )
            );

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "TRUNCATE TABLE " + history
                    )
            );

            assertPermissionDenied(
                    () -> queryLong(
                            connection,
                            "SELECT COUNT(*) FROM " + history
                    )
            );
        }

        try (Connection connection = migratorConnection()) {

            assertEquals(
                    expectedMigrations,
                    queryLong(
                            connection,
                            """
                            SELECT COUNT(*)
                            FROM %s
                            WHERE success = true
                              AND version IS NOT NULL
                            """.formatted(history)
                    )
            );
        }
    }
}