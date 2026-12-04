package com.tirestore.database.config;

public record DatabaseTestConfig(
        String serviceName,
        String databaseName,
        String applicationSchema,
        String migrationSchema,
        String migratorUsername,
        String runtimeUsername,
        String migratorPasswordEnv,
        String runtimePasswordEnv
) {

    public DatabaseTestConfig {

        validate(
                "serviceName",
                serviceName,
                "[a-z][a-z0-9-]*"
        );

        validateIdentifier("databaseName", databaseName);
        validateIdentifier("applicationSchema", applicationSchema);
        validateIdentifier("migrationSchema", migrationSchema);
        validateIdentifier("migratorUsername", migratorUsername);
        validateIdentifier("runtimeUsername", runtimeUsername);

        validate(
                "migratorPasswordEnv",
                migratorPasswordEnv,
                "[A-Z_][A-Z0-9_]*"
        );

        validate(
                "runtimePasswordEnv",
                runtimePasswordEnv,
                "[A-Z_][A-Z0-9_]*"
        );

        if (applicationSchema.equals(migrationSchema)) {
            throw new IllegalArgumentException(
                    "Application and migration schemas must differ"
            );
        }

        if (migratorUsername.equals(runtimeUsername)) {
            throw new IllegalArgumentException(
                    "Migrator and runtime roles must differ"
            );
        }

        if (migratorPasswordEnv.equals(runtimePasswordEnv)) {
            throw new IllegalArgumentException(
                    "Password environment variables must differ"
            );
        }

        if (databaseName.equals("postgres")
                || databaseName.equals("template0")
                || databaseName.equals("template1")
                || databaseName.equals("foreign_service_db")) {

            throw new IllegalArgumentException(
                    "Reserved database name: " + databaseName
            );
        }

        if (applicationSchema.equals("foreign_service")
                || migrationSchema.equals("foreign_service")) {

            throw new IllegalArgumentException(
                    "Schema conflicts with isolation test fixture"
            );
        }
    }

    private static void validateIdentifier(
            String field,
            String value
    ) {

        validate(
                field,
                value,
                "[a-z_][a-z0-9_]{0,62}"
        );
    }

    private static void validate(
            String field,
            String value,
            String pattern
    ) {

        if (value == null || !value.matches(pattern)) {

            throw new IllegalArgumentException(
                    "Invalid configuration field: " + field
            );
        }
    }
}