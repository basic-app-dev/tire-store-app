package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;

import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseProvisioningTests extends DatabaseTestSupport {

    @Test
    void provisioningDoesNotInheritUnconfiguredExtensions() throws Exception {
        var options = new org.yaml.snakeyaml.LoaderOptions();

        options.setAllowDuplicateKeys(false);

        var yaml = new org.yaml.snakeyaml.Yaml(
                new org.yaml.snakeyaml.constructor.SafeConstructor(options));

        var configFile = com.tirestore.database.config.ServiceConfigLoader
                .provisionerDirectory().resolve("databases")
                .resolve(config.serviceName() + ".yml");

        java.util.Set<String> expected = new java.util.TreeSet<>();

        try (var input = java.nio.file.Files.newInputStream(configFile)) {
            java.util.Map<?, ?> root = yaml.load(input);

            var database = (java.util.Map<?, ?>) root.get("database");

            assertInstanceOf(java.util.List.class, database.get("extensions"));

            for (Object extension : (java.util.List<?>) database.get("extensions")) {
                assertInstanceOf(String.class, extension);
                expected.add((String) extension);
            }
        }

        // plpgsql is a PostgreSQL baseline extension, not an application extension.
        expected.remove("plpgsql");
        String expectedNames = String.join(",", expected);

        // A separate fixture keeps the contaminated template and fresh database
        var fixture = new DatabaseTestSupport() {
            @Override
            protected void provisionDatabase() throws Exception {
                try (Connection connection = adminConnection("template1")) {
                    assertEquals(2, queryLong(connection,
                            "SELECT count(DISTINCT name) FROM pg_available_extensions "
                                    + "WHERE name IN ('postgis', 'btree_gist')"));

                    execute(connection, "CREATE EXTENSION IF NOT EXISTS postgis");

                    execute(connection, "CREATE EXTENSION IF NOT EXISTS btree_gist");

                    assertEquals(2, queryLong(connection,
                            "SELECT count(*) FROM pg_extension "
                                    + "WHERE extname IN ('postgis', 'btree_gist')"));
                }
                super.provisionDatabase();
            }

            void verifyConfiguredExtensions() throws Exception {
                try (Connection connection = adminConnection()) {
                    assertEquals(expectedNames, queryString(connection,
                            "SELECT coalesce(string_agg(extname, ',' ORDER BY extname), '') "
                                    + "FROM pg_extension WHERE extname <> 'plpgsql'"),
                            "Service database must contain only configured extensions");
                }
            }

            void verifyFreshAndRepeatedProvisioning() throws Exception {
                try {
                    startDatabase();
                    verifyConfiguredExtensions();
                    provisionDatabase();
                    verifyConfiguredExtensions();
                } finally {
                    stopDatabase();
                }
            }
        };

        fixture.verifyFreshAndRepeatedProvisioning();
    }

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