package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseConnectionTests extends DatabaseTestSupport {

    @Test
    void runtimeDatabaseConnectionSucceeds()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertTrue(connection.isValid(5));
        }
    }

    @Test
    void migratorDatabaseConnectionSucceeds()
            throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertTrue(connection.isValid(5));

            assertEquals(
                    config.migratorUsername(),
                    queryString(
                            connection,
                            "SELECT current_user"
                    )
            );
        }
    }

    @Test
    void runtimeUsesCorrectDatabase()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    config.databaseName(),
                    queryString(
                            connection,
                            "SELECT current_database()"
                    )
            );
        }
    }

    @Test
    void runtimeUsesCorrectRole()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    config.runtimeUsername(),
                    queryString(
                            connection,
                            "SELECT current_user"
                    )
            );
        }
    }

    @Test
    void invalidRuntimePasswordIsRejected() {

        SQLException exception = assertThrows(
                SQLException.class,
                () -> {

                    try (
                            Connection ignored =
                                    DriverManager.getConnection(
                                            jdbcUrl(),
                                            config.runtimeUsername(),
                                            runtimePassword + "-invalid"
                                    )
                    ) {
                        // Authentication must fail.
                    }
                }
        );

        assertEquals(
                "28P01",
                exception.getSQLState()
        );
    }
}