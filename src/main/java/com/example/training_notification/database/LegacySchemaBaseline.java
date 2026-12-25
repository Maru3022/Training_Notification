package com.example.training_notification.database;

import org.flywaydb.core.Flyway;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

public final class LegacySchemaBaseline {

    private static final String VALIDATION_RESOURCE = "/db/validate_legacy_schema.sql";

    private LegacySchemaBaseline() {
    }

    public static void baseline(String jdbcUrl, String username, String password,
                                String schema, int version) throws SQLException {
        validateArguments(jdbcUrl, schema, version);
        validateSchema(jdbcUrl, username, password, schema, version);

        Flyway.configure()
                .dataSource(jdbcUrl, username, password)
                .locations("classpath:db/migration")
                .schemas(schema)
                .defaultSchema(schema)
                .baselineVersion(Integer.toString(version))
                .baselineDescription("operator-verified legacy notification schema")
                .load()
                .baseline();
    }

    public static void main(String[] args) {
        if (args.length != 1 || !(args[0].equals("1") || args[0].equals("2"))) {
            System.err.println("Usage: LegacySchemaBaseline <1|2>");
            System.exit(2);
            return;
        }

        String jdbcUrl = requiredEnvironment("SPRING_DATASOURCE_URL");
        String username = requiredEnvironment("SPRING_DATASOURCE_USERNAME");
        String password = requiredEnvironment("SPRING_DATASOURCE_PASSWORD");
        String schema = requiredEnvironment("SPRING_FLYWAY_SCHEMAS");
        if (schema.contains(",")) {
            System.err.println("Set SPRING_FLYWAY_SCHEMAS to exactly one schema.");
            System.exit(2);
            return;
        }

        try {
            baseline(jdbcUrl, username, password, schema, Integer.parseInt(args[0]));
            System.out.printf("Legacy schema validated and baselined at V%s.%n", args[0]);
        } catch (Exception failure) {
            String validationError = validationError(failure);
            if (validationError != null) {
                System.err.println(validationError + " No baseline was applied.");
            } else {
                System.err.println("Legacy schema validation or Flyway baseline failed. "
                        + "No schema objects were repaired automatically.");
            }
            System.exit(1);
        }
    }

    private static void validateSchema(String jdbcUrl, String username, String password,
                                       String schema, int version) throws SQLException {
        String validationSql = loadValidationSql();
        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setSchema(schema);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT set_config('fitflow.baseline_version', '"
                        + version + "', true)");
                statement.execute(validationSql);
                connection.rollback();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private static String loadValidationSql() {
        try (InputStream input = LegacySchemaBaseline.class.getResourceAsStream(VALIDATION_RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("Legacy schema validation SQL is unavailable.");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Legacy schema validation SQL could not be loaded.", failure);
        }
    }

    private static void validateArguments(String jdbcUrl, String schema, int version) {
        if (jdbcUrl == null || jdbcUrl.isBlank()
                || schema == null || !schema.matches("[A-Za-z_][A-Za-z0-9_]*")
                || (version != 1 && version != 2)) {
            throw new IllegalArgumentException("Invalid legacy baseline configuration.");
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            System.err.printf("Required environment variable %s is not set.%n", name);
            System.exit(2);
        }
        return value;
    }

    private static String validationError(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlFailure
                    && sqlFailure.getMessage() != null
                    && sqlFailure.getMessage().startsWith("LEGACY_SCHEMA: ")) {
                return sqlFailure.getMessage().substring("LEGACY_SCHEMA: ".length());
            }
        }
        return null;
    }
}
