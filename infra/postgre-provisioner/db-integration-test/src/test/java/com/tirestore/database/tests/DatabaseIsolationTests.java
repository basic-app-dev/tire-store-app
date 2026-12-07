package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

class DatabaseIsolationTests extends DatabaseTestSupport {

    private static final String FOREIGN_DATABASE =
            "foreign_service_db";

    private static final String FOREIGN_SCHEMA =
            "foreign_service";

    @BeforeAll
    void createForeignResources() throws SQLException {

        try (Connection connection = adminConnection("postgres")) {

            execute(
                    connection,
                    "CREATE DATABASE " + FOREIGN_DATABASE
            );

            execute(
                    connection,
                    """
                    REVOKE ALL PRIVILEGES
                    ON DATABASE %s
                    FROM PUBLIC
                    """.formatted(FOREIGN_DATABASE)
            );
        }

        try (Connection connection = adminConnection(FOREIGN_DATABASE)) {

            execute(
                    connection,
                    """
                    CREATE TABLE public.protected_records (
                        id BIGINT PRIMARY KEY,
                        name TEXT
                    )
                    """
            );
        }

        try (Connection connection = adminConnection()) {

            execute(
                    connection,
                    "CREATE SCHEMA " + FOREIGN_SCHEMA
            );

            execute(
                    connection,
                    """
                    REVOKE ALL PRIVILEGES
                    ON SCHEMA %s
                    FROM PUBLIC
                    """.formatted(FOREIGN_SCHEMA)
            );

            execute(
                    connection,
                    """
                    CREATE TABLE %s.protected_records (
                        id BIGINT PRIMARY KEY,
                        name TEXT
                    )
                    """.formatted(FOREIGN_SCHEMA)
            );

            execute(
                    connection,
                    """
                    INSERT INTO %s.protected_records
                    VALUES (1, 'protected')
                    """.formatted(FOREIGN_SCHEMA)
            );
        }
    }

    // Scenario 8

    @Test
    void runtimeCannotConnectToForeignDatabase() {

        assertPermissionDenied(
                () -> {

                    try (
                            Connection ignored =
                                    runtimeConnection(FOREIGN_DATABASE)
                    ) {
                        // Connection must be denied.
                    }
                }
        );
    }

    @Test
    void migratorCannotConnectToForeignDatabase() {

        assertPermissionDenied(
                () -> {

                    try (
                            Connection ignored =
                                    migratorConnection(FOREIGN_DATABASE)
                    ) {
                        // Connection must be denied.
                    }
                }
        );
    }

    @Test
    void runtimeCannotConnectToAdminDatabase() {

        assertPermissionDenied(
                () -> {

                    try (
                            Connection ignored =
                                    runtimeConnection("postgres")
                    ) {
                        // Connection must be denied.
                    }
                }
        );
    }

    @Test
    void migratorCannotConnectToAdminDatabase() {

        assertPermissionDenied(
                () -> {

                    try (
                            Connection ignored =
                                    migratorConnection("postgres")
                    ) {
                        // Connection must be denied.
                    }
                }
        );
    }

    // Scenario 9

    @Test
    void runtimeCannotReadForeignSchema()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> queryLong(
                            connection,
                            """
                            SELECT COUNT(*)
                            FROM foreign_service.protected_records
                            """
                    )
            );
        }
    }

    @Test
    void runtimeCannotWriteForeignSchema()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            INSERT INTO foreign_service.protected_records
                            VALUES (2, 'unauthorized')
                            """
                    )
            );
        }
    }

    @Test
    void migratorCannotReadForeignSchema()
            throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertPermissionDenied(
                    () -> queryLong(
                            connection,
                            """
                            SELECT COUNT(*)
                            FROM foreign_service.protected_records
                            """
                    )
            );
        }
    }

    @Test
    void migratorCannotCreateTableInForeignSchema()
            throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            CREATE TABLE foreign_service.unauthorized (
                                id BIGINT PRIMARY KEY
                            )
                            """
                    )
            );
        }
    }

    @Test
    void runtimeCannotCreateTableInPublicSchema()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            CREATE TABLE public.unauthorized (
                                id BIGINT PRIMARY KEY
                            )
                            """
                    )
            );
        }
    }

    @Test
    void migratorCannotCreateTableInPublicSchema()
            throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            CREATE TABLE public.unauthorized (
                                id BIGINT PRIMARY KEY
                            )
                            """
                    )
            );
        }
    }

    @Test
    void runtimeCannotCreateSchema()
            throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "CREATE SCHEMA unauthorized_schema"
                    )
            );
        }
    }

    @Test
    void migratorCannotCreateSchema()
            throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "CREATE SCHEMA unauthorized_schema"
                    )
            );
        }
    }
}