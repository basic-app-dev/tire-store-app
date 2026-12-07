package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class DatabasePermissionTests extends DatabaseTestSupport {

    private String table;

    private String unauthorizedTable;

    @BeforeEach
    void createFixture() throws SQLException {

        table = applicationTable("permission_test_records");

        unauthorizedTable =
                applicationTable("unauthorized_records");

        try (Connection connection = migratorConnection()) {

            execute(
                    connection,
                    """
                    CREATE TABLE %s (
                        id BIGINT PRIMARY KEY,
                        name TEXT NOT NULL
                    )
                    """.formatted(table)
            );

            execute(
                    connection,
                    """
                    INSERT INTO %s
                    VALUES (1, 'initial')
                    """.formatted(table)
            );
        }
    }

    @AfterEach
    void removeFixture() throws SQLException {

        try (Connection connection = migratorConnection()) {

            execute(
                    connection,
                    "DROP TABLE IF EXISTS " + table
            );

            execute(
                    connection,
                    "DROP TABLE IF EXISTS " + unauthorizedTable
            );
        }
    }

    // Scenario 3

    @Test
    void migratorCanCreateTable() throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertDoesNotThrow(
                    () -> execute(
                            connection,
                            """
                            CREATE TABLE %s (
                                id BIGINT PRIMARY KEY
                            )
                            """.formatted(unauthorizedTable)
                    )
            );
        }
    }

    @Test
    void migratorCanAlterTable() throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertDoesNotThrow(
                    () -> execute(
                            connection,
                            """
                            ALTER TABLE %s
                            ADD COLUMN description TEXT
                            """.formatted(table)
                    )
            );
        }
    }

    @Test
    void migratorCanDropTable() throws SQLException {

        try (Connection connection = migratorConnection()) {

            assertDoesNotThrow(
                    () -> execute(
                            connection,
                            "DROP TABLE " + table
                    )
            );
        }
    }

    // Scenario 4

    @Test
    void runtimeCanSelect() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    1,
                    queryLong(
                            connection,
                            "SELECT COUNT(*) FROM " + table
                    )
            );
        }
    }

    @Test
    void runtimeCanInsert() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    1,
                    update(
                            connection,
                            """
                            INSERT INTO %s
                            VALUES (2, 'inserted')
                            """.formatted(table)
                    )
            );

            assertEquals(
                    2,
                    queryLong(
                            connection,
                            "SELECT COUNT(*) FROM " + table
                    )
            );
        }
    }

    @Test
    void runtimeCanUpdate() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    1,
                    update(
                            connection,
                            """
                            UPDATE %s
                            SET name = 'updated'
                            WHERE id = 1
                            """.formatted(table)
                    )
            );

            assertEquals(
                    "updated",
                    queryString(
                            connection,
                            """
                            SELECT name
                            FROM %s
                            WHERE id = 1
                            """.formatted(table)
                    )
            );
        }
    }

    @Test
    void runtimeCanDelete() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertEquals(
                    1,
                    update(
                            connection,
                            "DELETE FROM " + table
                                    + " WHERE id = 1"
                    )
            );

            assertEquals(
                    0,
                    queryLong(
                            connection,
                            "SELECT COUNT(*) FROM " + table
                    )
            );
        }
    }

    // Scenario 5

    @Test
    void runtimeCannotCreateTable() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            CREATE TABLE %s (
                                id BIGINT PRIMARY KEY
                            )
                            """.formatted(unauthorizedTable)
                    )
            );
        }
    }

    // Scenario 6

    @Test
    void runtimeCannotAlterTable() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            ALTER TABLE %s
                            ADD COLUMN unauthorized TEXT
                            """.formatted(table)
                    )
            );
        }
    }

    @Test
    void runtimeCannotDropTable() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "DROP TABLE " + table
                    )
            );
        }
    }

    @Test
    void runtimeCannotTruncateTable() throws SQLException {

        try (Connection connection = runtimeConnection()) {

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "TRUNCATE TABLE " + table
                    )
            );
        }
    }
}