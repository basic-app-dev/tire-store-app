package com.tirestore.database.tests;

import com.tirestore.database.support.DatabaseTestSupport;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.condition.EnabledIfSystemProperty(
    named = "database.test.service", matches = "identity-access")
class DatabaseExtensionTests extends DatabaseTestSupport {
    @Override
    protected void provisionDatabase() throws Exception {
        // Deliberately contaminate the default template in this disposable container.
        // Production provisioning must use template0 instead of inheriting extensions.
        if (config.serviceName().equals("identity-access")) {
            try (Connection connection = adminConnection("template1")) {
                execute(connection, "CREATE EXTENSION IF NOT EXISTS postgis");
                execute(connection, "CREATE EXTENSION IF NOT EXISTS btree_gist");
                assertEquals(2, queryLong(connection,
                    "SELECT count(*) FROM pg_extension WHERE extname IN ('postgis', 'btree_gist')"));
            }
        }
        super.provisionDatabase();
    }

    @Test
    void serviceRolesCannotConnectToKeycloakDatabase() throws Exception {
        try (Connection connection = adminConnection("postgres")) {
            execute(connection, "CREATE DATABASE keycloak_test_db TEMPLATE template0");
            execute(connection, "REVOKE ALL ON DATABASE keycloak_test_db FROM PUBLIC");
        }
        java.sql.SQLException runtimeFailure = assertThrows(java.sql.SQLException.class,
            () -> { try (Connection ignored = runtimeConnection("keycloak_test_db")) {} });
        java.sql.SQLException migratorFailure = assertThrows(java.sql.SQLException.class,
            () -> { try (Connection ignored = migratorConnection("keycloak_test_db")) {} });
        assertEquals("42501", runtimeFailure.getSQLState());
        assertEquals("42501", migratorFailure.getSQLState());
    }

    @Test
    void freshProvisioningCreatesNoDomainTables() throws Exception {
        try (Connection connection = adminConnection()) {
            assertEquals(0, queryLong(connection,
                "SELECT count(*) FROM pg_tables WHERE schemaname = 'identity_access'"));
        }
    }

    @Test
    void identityDatabaseDoesNotInheritSpatialExtensions() throws Exception {
        try (Connection connection = adminConnection()) {
            assertEquals(0, queryLong(connection,
                "SELECT count(*) FROM pg_extension WHERE extname IN ('postgis', 'btree_gist')"));
        }
    }
}
