package com.tirestore.database.config;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class ServiceConfigLoader {

    private ServiceConfigLoader() {
    }

    public static Path provisionerDirectory() {

        String value = System.getProperty(
                "database.test.provisioner"
        );

        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing database.test.provisioner property"
            );
        }

        Path directory = Path.of(value)
                .toAbsolutePath()
                .normalize();

        if (!Files.isDirectory(directory.resolve("databases"))
                || !Files.isRegularFile(
                        directory.resolve("playbooks/provision.yml")
                )) {

            throw new IllegalStateException(
                    "Invalid provisioner directory: " + directory
            );
        }

        return directory;
    }

    public static DatabaseTestConfig loadSelectedService()
            throws IOException {

        String service = System.getProperty(
                "database.test.service"
        );

        if (service == null || service.isBlank()) {

            throw new IllegalStateException(
                    "Missing database.test.service property"
            );
        }

        return load(service);
    }

    public static DatabaseTestConfig load(String service)
            throws IOException {

        if (service == null
                || !service.matches("[a-z][a-z0-9-]*")) {

            throw new IllegalArgumentException(
                    "Invalid service name: " + service
            );
        }

        Path file = provisionerDirectory()
                .resolve("databases")
                .resolve(service + ".yml");

        if (!Files.isRegularFile(file)) {

            throw new IllegalArgumentException(
                    "Configuration not found: " + file
            );
        }

        LoaderOptions options = new LoaderOptions();

        options.setAllowDuplicateKeys(false);

        Yaml yaml = new Yaml(
                new SafeConstructor(options)
        );

        try (InputStream input = Files.newInputStream(file)) {

            Map<?, ?> root = requireMap(
                    yaml.load(input),
                    "root"
            );

            Map<?, ?> database = requireMap(
                    root.get("database"),
                    "database"
            );

            Map<?, ?> roles = requireMap(
                    database.get("roles"),
                    "roles"
            );

            Map<?, ?> migrator = requireMap(
                    roles.get("migrator"),
                    "migrator"
            );

            Map<?, ?> runtime = requireMap(
                    roles.get("runtime"),
                    "runtime"
            );

            return new DatabaseTestConfig(
                    service,
                    requireString(database, "name"),
                    requireString(database, "schema"),
                    requireString(database, "migration_schema"),
                    requireString(migrator, "name"),
                    requireString(runtime, "name"),
                    requireString(migrator, "password_env"),
                    requireString(runtime, "password_env")
            );
        }
    }

    private static Map<?, ?> requireMap(
            Object value,
            String field
    ) {

        if (!(value instanceof Map<?, ?> map)) {

            throw new IllegalArgumentException(
                    "Invalid YAML mapping: " + field
            );
        }

        return map;
    }

    private static String requireString(
            Map<?, ?> map,
            String field
    ) {

        Object value = map.get(field);

        if (!(value instanceof String text)
                || text.isBlank()) {

            throw new IllegalArgumentException(
                    "Invalid YAML field: " + field
            );
        }

        return text;
    }
}