package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;

import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseProvisioningTests extends DatabaseTestSupport {

    // Scenario 10

    @Test
    void repeatedProvisioningPreservesDatabaseState()
            throws Exception {

        String table = applicationTable(
                "provisioning_test_records"
        );

        String metadataTable = migrationTable(
                "provisioning_test_metadata"
        );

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
                    CREATE TABLE %s (
                        id BIGINT PRIMARY KEY
                    )
                    """.formatted(metadataTable)
            );

            execute(
                    connection,
                    "INSERT INTO " + metadataTable + " VALUES (1)"
            );
        }

        try (Connection connection = runtimeConnection()) {

            execute(
                    connection,
                    """
                    INSERT INTO %s
                    VALUES
                        (1, 'first'),
                        (2, 'second'),
                        (3, 'third')
                    """.formatted(table)
            );
        }

        // Execute the actual Ansible provisioner again.

        provisionDatabase();

        try (Connection connection = runtimeConnection()) {

            assertTrue(connection.isValid(5));

            assertEquals(
                    config.runtimeUsername(),
                    queryString(
                            connection,
                            "SELECT current_user"
                    )
            );

            assertEquals(
                    3,
                    queryLong(
                            connection,
                            "SELECT COUNT(*) FROM " + table
                    )
            );

            assertEquals(
                    "second",
                    queryString(
                            connection,
                            """
                            SELECT name
                            FROM %s
                            WHERE id = 2
                            """.formatted(table)
                    )
            );

            assertEquals(
                    1,
                    update(
                            connection,
                            """
                            INSERT INTO %s
                            VALUES (4, 'fourth')
                            """.formatted(table)
                    )
            );

            assertEquals(
                    1,
                    update(
                            connection,
                            """
                            UPDATE %s
                            SET name = 'modified'
                            WHERE id = 4
                            """.formatted(table)
                    )
            );

            assertEquals(
                    1,
                    update(
                            connection,
                            "DELETE FROM " + table + " WHERE id = 4"
                    )
            );

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            """
                            ALTER TABLE %s
                            ADD COLUMN unauthorized TEXT
                            """.formatted(table)
                    )
            );

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "DROP TABLE " + table
                    )
            );

            assertPermissionDenied(
                    () -> execute(
                            connection,
                            "DELETE FROM " + metadataTable
                    )
            );
        }

        try (Connection connection = migratorConnection()) {

            assertTrue(connection.isValid(5));

            assertEquals(
                    config.migratorUsername(),
                    queryString(
                            connection,
                            "SELECT current_user"
                    )
            );

            assertEquals(
                    1,
                    queryLong(
                            connection,
                            "SELECT COUNT(*) FROM " + metadataTable
                    )
            );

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
}