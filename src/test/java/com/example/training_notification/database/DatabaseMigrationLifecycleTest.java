package com.example.training_notification.database;

import com.example.training_notification.TrainingNotificationApplication;
import com.example.training_notification.database.LegacySchemaBaseline;
import org.flywaydb.core.Flyway;
import org.springframework.dao.DataAccessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class DatabaseMigrationLifecycleTest {

    @Test
    void rejectsUnsafeSchemaNamesAndUnsupportedBaselineVersionsBeforeConnecting() {
        String jdbcUrl = "jdbc:postgresql://localhost:5432/not-used";

        assertThrows(IllegalArgumentException.class,
                () -> LegacySchemaBaseline.baseline(jdbcUrl, "user", "password",
                        "public; DROP TABLE users", 1));
        assertThrows(IllegalArgumentException.class,
                () -> LegacySchemaBaseline.baseline(jdbcUrl, "user", "password",
                        "public", 3));
    }


    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("notification_migrations")
                    .withUsername("fitflow")
                    .withPassword("migration-test-only");

    @Test
    @Timeout(90)
    void cleanDatabaseMigratesAndHibernateValidatesTheCompleteEntitySchema() throws Exception {
        String schema = createSchema();

        try (ConfigurableApplicationContext context = startApplication(schema)) {
            Flyway flyway = context.getBean(Flyway.class);
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

            assertEquals(List.of("1", "2", "3", "4", "5", "6"), appliedVersions(flyway));
            assertEquals(List.of("1:SQL:true", "2:SQL:true", "3:SQL:true", "4:SQL:true", "5:SQL:true", "6:SQL:true"),
                    migrationHistory(jdbc, schema));
            assertEquals(4, countApplicationTables(jdbc, schema));
            assertEquals(4, countPrimaryKeys(jdbc, schema));
            assertEquals(1, countConstraint(jdbc, schema, "notification_logs", "u"));
            assertEquals(1, countConstraint(jdbc, schema, "saga_command_inbox", "c"));
            assertEquals(1, countIndex(jdbc, schema, "idx_notification_correlation"));
            assertEquals("YES", columnValue(jdbc, schema, "outbox", "id", "is_identity"));
            assertEquals("NO", columnValue(jdbc, schema, "saga_command_inbox", "created_at", "is_nullable"));
            assertEquals("NO", columnValue(jdbc, schema, "saga_command_inbox", "request_hash", "is_nullable"));
            assertEquals("NO", columnValue(jdbc, schema, "saga_command_inbox", "operation", "is_nullable"));
            assertEquals("64", columnValue(jdbc, schema, "saga_command_inbox",
                    "request_hash", "character_maximum_length"));
            assertEquals("0", columnValue(jdbc, schema, "notification_logs",
                    "attempt_count", "column_default").replaceAll("\\D", ""));
            assertEquals("32", columnValue(jdbc, schema, "notification_logs",
                    "error_kind", "character_maximum_length"));
            assertEquals("timestamp without time zone", columnValue(jdbc, schema, "notification_logs",
                    "next_attempt_at", "data_type"));
            assertEquals(1, countIndex(jdbc, schema, "idx_notification_delivery_recovery"));
            assertEquals(1, countIndex(jdbc, schema, "idx_notification_processing_recovery"));
            assertThrows(DataAccessException.class, () -> jdbc.update("""
                    INSERT INTO saga_command_inbox (command_id, request_hash, operation)
                    VALUES ('invalid-operation', ?, 'INVALID')
                    """, "a".repeat(64)));
        }
    }

    @Test
    @Timeout(90)
    void repeatedApplicationStartupKeepsFlywayHistoryAndSchemaStable() throws Exception {
        String schema = createSchema();
        List<String> checksums;

        try (ConfigurableApplicationContext first = startApplication(schema)) {
            JdbcTemplate jdbc = first.getBean(JdbcTemplate.class);
            checksums = migrationChecksums(jdbc, schema);
            assertEquals(6, checksums.size());
        }

        try (ConfigurableApplicationContext second = startApplication(schema)) {
            JdbcTemplate jdbc = second.getBean(JdbcTemplate.class);
            assertEquals(List.of("1", "2", "3", "4", "5", "6"), appliedVersions(second.getBean(Flyway.class)));
            assertEquals(checksums, migrationChecksums(jdbc, schema));
            assertEquals(List.of("1:SQL:true", "2:SQL:true", "3:SQL:true", "4:SQL:true", "5:SQL:true", "6:SQL:true"),
                    migrationHistory(jdbc, schema));
            assertEquals(4, countApplicationTables(jdbc, schema));
        }
    }

    @Test
    @Timeout(90)
    void validatedLegacySchemaBaselinedAtV1RunsRemainingMigrations() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        baseline(schema, "1");

        try (ConfigurableApplicationContext context = startApplication(schema)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

            assertEquals(List.of("1", "2", "3", "4", "5", "6"), appliedVersions(context.getBean(Flyway.class)));
            assertEquals(List.of("1:BASELINE:true", "2:SQL:true", "3:SQL:true", "4:SQL:true", "5:SQL:true", "6:SQL:true"),
                    migrationHistory(jdbc, schema));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notification_logs WHERE correlation_id = 'legacy-v1'",
                    Integer.class));
            assertEquals(1, countConstraint(jdbc, schema, "saga_command_inbox", "c"));
            assertEquals("512", columnValue(jdbc, schema, "notification_logs", "email",
                    "character_maximum_length"));
            assertEquals("text", columnValue(jdbc, schema, "notification_logs", "error_message", "data_type"));
        }
    }

    @Test
    @Timeout(90)
    void verifiedLegacyInboxBaselinedAtV2IsReconciledWithoutRecreatingIt() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, true);
        baseline(schema, "2");

        try (ConfigurableApplicationContext context = startApplication(schema)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

            assertEquals(List.of("2", "3", "4", "5", "6"), appliedVersions(context.getBean(Flyway.class)));
            assertEquals(List.of("2:BASELINE:true", "3:SQL:true", "4:SQL:true", "5:SQL:true", "6:SQL:true"),
                    migrationHistory(jdbc, schema));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM saga_command_inbox WHERE command_id = 'legacy-command'",
                    Integer.class));
            assertEquals(1, countConstraint(jdbc, schema, "saga_command_inbox", "c"));
            assertEquals("CURRENT_TIMESTAMP", columnValue(jdbc, schema, "saga_command_inbox",
                    "created_at", "column_default").toUpperCase());
        }
    }

    @Test
    @Timeout(90)
    void validatedLegacyInboxWithV2CharHashPreservesCanonicalHash() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, true);
        executeSql(schema, """
                ALTER TABLE saga_command_inbox
                ALTER COLUMN request_hash TYPE CHAR(64)
                """);
        baseline(schema, "2");

        try (ConfigurableApplicationContext context = startApplication(schema)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

            assertEquals("a".repeat(64), jdbc.queryForObject(
                    "SELECT request_hash FROM saga_command_inbox WHERE command_id = 'legacy-command'",
                    String.class));
            assertEquals("character", columnValue(jdbc, schema, "saga_command_inbox",
                    "request_hash", "data_type"));
        }
    }

    @Test
    @Timeout(90)
    void validatedLegacySchemaWithoutUsersOrOutboxCreatesThemThroughFlyway() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, "DROP TABLE outbox");
        executeSql(schema, "DROP TABLE users");
        baseline(schema, "1");

        try (ConfigurableApplicationContext context = startApplication(schema)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

            assertEquals(4, countApplicationTables(jdbc, schema));
            assertEquals(List.of("1", "2", "3", "4", "5", "6"),
                    appliedVersions(context.getBean(Flyway.class)));
        }
    }

    @Test
    @Timeout(90)
    void validatedOperationCheckDoesNotDependOnItsConstraintName() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, true);
        executeSql(schema, """
                ALTER TABLE saga_command_inbox
                ADD CONSTRAINT legacy_operation_guard
                CHECK (operation IN ('EXECUTE', 'COMPENSATE'))
                """);
        baseline(schema, "2");

        try (ConfigurableApplicationContext context = startApplication(schema)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);

            assertEquals(1, countConstraint(jdbc, schema, "saga_command_inbox", "c"));
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM pg_constraint constraint_row
                    JOIN pg_class table_row ON table_row.oid = constraint_row.conrelid
                    JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
                    WHERE schema_row.nspname = ?
                      AND table_row.relname = 'saga_command_inbox'
                      AND constraint_row.conname = 'legacy_operation_guard'
                    """, Integer.class, schema));
        }
    }

    @Test
    @Timeout(60)
    void refusesToAutomaticallyBaselineAnUntrackedNonEmptySchema() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);

        RuntimeException failure = assertThrows(RuntimeException.class, () -> startApplication(schema));

        assertTrue(messages(failure).contains("non-empty schema"));
        assertFalse(hasFlywayHistory(schema));
    }

    @Test
    @Timeout(90)
    void hibernateValidationRejectsAnIncompatibleSchemaEvenAfterAnOperatorBaseline() throws Exception {
        String schema = createSchema();
        createLegacyLogTableMissingMappedColumn(schema);

        SQLException failure = assertThrows(SQLException.class, () -> baseline(schema, "1"));

        assertTrue(messages(failure).contains("required columns have incompatible types or nullability"));
        assertFalse(hasFlywayHistory(schema));
    }

    @Test
    @Timeout(90)
    void migrationRefusesLegacyColumnsWithIncompatibleTypes() throws Exception {
        String schema = createSchema();
        createLegacyLogTableWithWrongEmailType(schema);
        SQLException failure = assertThrows(SQLException.class, () -> baseline(schema, "1"));

        assertTrue(messages(failure).contains("required columns have incompatible types or nullability"));
        assertFalse(hasFlywayHistory(schema));
    }

    @Test
    @Timeout(60)
    void baselineRejectsMissingPrimaryKeyWithoutChangingLegacySchemaOrData() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, "ALTER TABLE notification_logs DROP CONSTRAINT notification_logs_pkey");

        assertBaselineRejectedWithoutChanges(schema,
                "required primary key or unique constraint is missing");
    }

    @Test
    @Timeout(60)
    void baselineRejectsMissingUniqueConstraintWithoutChangingLegacySchemaOrData() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema,
                "ALTER TABLE notification_logs DROP CONSTRAINT notification_logs_correlation_id_key");

        assertBaselineRejectedWithoutChanges(schema,
                "required primary key or unique constraint is missing");
    }

    @Test
    @Timeout(60)
    void baselineRejectsMissingCorrelationIndexWithoutChangingLegacySchemaOrData() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, "DROP INDEX idx_notification_correlation");

        assertBaselineRejectedWithoutChanges(schema,
                "notification correlation index is missing or malformed");
    }

    @Test
    @Timeout(60)
    void baselineRejectsWrongOperationCheckEvenWhenItsNameIsExpected() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, true);
        executeSql(schema, """
                ALTER TABLE saga_command_inbox
                ADD CONSTRAINT saga_command_inbox_operation_check
                CHECK (operation <> 'COMPENSATE')
                """);

        assertBaselineRejectedWithoutChanges(schema, 2,
                "Inbox operation CHECK has an unsupported definition");
    }

    @Test
    @Timeout(60)
    void baselineRejectsPartiallyCreatedUsersOrOutboxTables() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, "ALTER TABLE users DROP COLUMN full_name");

        assertBaselineRejectedWithoutChanges(schema,
                "required columns have incompatible types or nullability");
    }

    @Test
    @Timeout(60)
    void baselineRejectsMissingRequiredNotNullColumn() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, "ALTER TABLE users ALTER COLUMN email DROP NOT NULL");

        assertBaselineRejectedWithoutChanges(schema,
                "required columns have incompatible types or nullability");
    }

    @Test
    @Timeout(60)
    void baselineRejectsUnsupportedCharColumnsAndPreservesLegacyValue() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, """
                ALTER TABLE notification_logs
                ALTER COLUMN email TYPE CHAR(512)
                """);
        executeSql(schema, """
                UPDATE notification_logs
                SET email = 'user@example.test  '
                WHERE correlation_id = 'legacy-v1'
                """);

        assertBaselineRejectedWithoutChanges(schema, 1,
                "incompatible types or nullability|fixed-width CHAR notification columns are unsupported");
        assertEquals("character", columnValue(schema, "notification_logs", "email", "data_type"));
        assertEquals("user@example.test", queryString(schema,
                "SELECT email::text FROM notification_logs WHERE correlation_id = 'legacy-v1'"));
        assertEquals("user@example.test", queryString(schema,
                "SELECT CAST('user@example.test  '::CHAR(32) AS VARCHAR(32))"));
    }

    @Test
    @Timeout(60)
    void baselineRejectsTrailingSpaceHashWithoutTrimmingOrChangingIt() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, true);
        String hash = "a".repeat(63) + " ";
        executeSql(schema, """
                UPDATE saga_command_inbox
                SET request_hash = '%s'
                WHERE command_id = 'legacy-command'
                """.formatted(hash));

        assertBaselineRejectedWithoutChanges(schema, 2,
                "Inbox contains a request hash that is not 64 lowercase hexadecimal characters");
        assertEquals(hash, queryString(schema,
                "SELECT request_hash FROM saga_command_inbox WHERE command_id = 'legacy-command'"));
        assertEquals("character varying",
                columnValue(schema, "saga_command_inbox", "request_hash", "data_type"));
    }

    @Test
    @Timeout(60)
    void baselineRejectsIncompleteOutboxAndPreservesItsStructure() throws Exception {
        String schema = createSchema();
        createLegacyTables(schema, false);
        executeSql(schema, "ALTER TABLE outbox ALTER COLUMN id DROP IDENTITY");

        assertBaselineRejectedWithoutChanges(schema, "outbox.id is not a BY DEFAULT identity column");
        assertEquals("NO", columnValue(schema, "outbox", "id", "is_identity"));
        assertFalse(hasFlywayHistory(schema));
    }

    private ConfigurableApplicationContext startApplication(String schema) {
        String url = POSTGRES.getJdbcUrl() + "&currentSchema=" + schema;
        return new SpringApplicationBuilder(TrainingNotificationApplication.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.datasource.url=" + url,
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.datasource.hikari.minimum-idle=1",
                        "--spring.datasource.hikari.maximum-pool-size=4",
                        "--spring.flyway.default-schema=" + schema,
                        "--spring.flyway.schemas=" + schema,
                        "--spring.flyway.enabled=true",
                        "--spring.kafka.bootstrap-servers=localhost:1",
                        "--spring.kafka.listener.auto-startup=false",
                        "--spring.cache.type=none",
                        "--spring.main.banner-mode=off",
                        "--spring.main.log-startup-info=false"
                );
    }

    private String createSchema() throws SQLException {
        String schema = "migration_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        return schema;
    }

    private void createLegacyTables(String schema, boolean withInbox) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute("""
                    CREATE TABLE notification_logs (
                        id UUID PRIMARY KEY,
                        correlation_id VARCHAR(255) UNIQUE,
                        user_id UUID,
                        email VARCHAR(255),
                        type VARCHAR(255),
                        status VARCHAR(255),
                        sent_at TIMESTAMP,
                        error_message VARCHAR(2000),
                        message VARCHAR(1000),
                        saga_id VARCHAR(255),
                        step VARCHAR(255)
                    )
                    """);
            statement.execute("CREATE INDEX idx_notification_correlation ON notification_logs(correlation_id)");
            statement.execute("""
                    INSERT INTO notification_logs
                        (id, correlation_id, email, type, status, error_message)
                    VALUES
                        ('00000000-0000-0000-0000-000000000001', 'legacy-v1',
                         'user@example.test', 'EMAIL', 'SENT', 'legacy delivery')
                    """);
            statement.execute("""
                    CREATE TABLE users (
                        id UUID PRIMARY KEY,
                        email VARCHAR(255) NOT NULL,
                        username VARCHAR(255),
                        full_name VARCHAR(255)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE outbox (
                        id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                        topic VARCHAR(255),
                        event_key VARCHAR(255),
                        payload TEXT,
                        status VARCHAR(255),
                        created_at TIMESTAMP,
                        processed_at TIMESTAMP
                    )
                    """);
            if (withInbox) {
                statement.execute("""
                        CREATE TABLE saga_command_inbox (
                            command_id VARCHAR(255) PRIMARY KEY,
                            request_hash VARCHAR(64) NOT NULL,
                            operation VARCHAR(16) NOT NULL,
                            response_payload TEXT,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL
                        )
                        """);
                statement.execute("""
                        INSERT INTO saga_command_inbox
                            (command_id, request_hash, operation, created_at)
                        VALUES
                            ('legacy-command', repeat('a', 64), 'EXECUTE', CURRENT_TIMESTAMP)
                        """);
            }
        }
    }

    private void createLegacyLogTableMissingMappedColumn(String schema) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute("""
                    CREATE TABLE notification_logs (
                        id UUID PRIMARY KEY,
                        correlation_id VARCHAR(255) UNIQUE,
                        user_id UUID,
                        email VARCHAR(512),
                        type VARCHAR(50),
                        status VARCHAR(50),
                        sent_at TIMESTAMP,
                        error_message TEXT,
                        message VARCHAR(1000),
                        saga_id VARCHAR(255)
                    )
                    """);
            statement.execute("CREATE INDEX idx_notification_correlation ON notification_logs(correlation_id)");
        }
    }

    private void createLegacyLogTableWithWrongEmailType(String schema) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute("""
                    CREATE TABLE notification_logs (
                        id UUID PRIMARY KEY,
                        correlation_id VARCHAR(255) UNIQUE,
                        user_id UUID,
                        email INTEGER,
                        type VARCHAR(50),
                        status VARCHAR(50),
                        sent_at TIMESTAMP,
                        error_message TEXT,
                        message VARCHAR(1000),
                        saga_id VARCHAR(255),
                        step VARCHAR(255)
                    )
                    """);
            statement.execute("CREATE INDEX idx_notification_correlation ON notification_logs(correlation_id)");
        }
    }

    private void baseline(String schema, String version) throws SQLException {
        LegacySchemaBaseline.baseline(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                schema, Integer.parseInt(version));
    }

    private void executeSql(String schema, String sql) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute(sql);
        }
    }

    private void assertBaselineRejectedWithoutChanges(String schema, String expectedMessage)
            throws SQLException {
        assertBaselineRejectedWithoutChanges(schema, 1, expectedMessage);
    }

    private void assertBaselineRejectedWithoutChanges(String schema, int version, String expectedMessage)
            throws SQLException {
        String structureBefore = schemaStructureSnapshot(schema);
        String dataBefore = schemaDataSnapshot(schema);

        SQLException failure = assertThrows(SQLException.class,
                () -> baseline(schema, Integer.toString(version)));

        assertTrue(messages(failure).matches("(?s).*(" + expectedMessage + ").*"));
        assertFalse(hasFlywayHistory(schema));
        assertEquals(structureBefore, schemaStructureSnapshot(schema));
        assertEquals(dataBefore, schemaDataSnapshot(schema));
    }

    private List<String> appliedVersions(Flyway flyway) {
        return List.of(flyway.info().applied()).stream()
                .filter(migration -> migration.getVersion() != null)
                .map(migration -> migration.getVersion().getVersion())
                .sorted()
                .toList();
    }

    private List<String> migrationChecksums(JdbcTemplate jdbc, String schema) {
        return jdbc.queryForList(
                "SELECT version || ':' || checksum FROM " + schema
                        + ".flyway_schema_history WHERE success ORDER BY installed_rank",
                String.class);
    }

    private List<String> migrationHistory(JdbcTemplate jdbc, String schema) {
        return jdbc.queryForList(
                "SELECT version || ':' || type || ':' || success FROM " + schema
                        + ".flyway_schema_history ORDER BY installed_rank",
                String.class);
    }

    private int countApplicationTables(JdbcTemplate jdbc, String schema) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM information_schema.tables
                WHERE table_schema = ?
                  AND table_name IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
                """, Integer.class, schema);
    }

    private int countPrimaryKeys(JdbcTemplate jdbc, String schema) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM pg_constraint constraint_row
                JOIN pg_class table_row ON table_row.oid = constraint_row.conrelid
                JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
                WHERE schema_row.nspname = ?
                  AND constraint_row.contype = 'p'
                  AND table_row.relname <> 'flyway_schema_history'
                """, Integer.class, schema);
    }

    private int countConstraint(JdbcTemplate jdbc, String schema, String table, String type) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM pg_constraint constraint_row
                JOIN pg_class table_row ON table_row.oid = constraint_row.conrelid
                JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
                WHERE schema_row.nspname = ?
                  AND table_row.relname = ?
                  AND constraint_row.contype = ?
                """, Integer.class, schema, table, type);
    }

    private int countIndex(JdbcTemplate jdbc, String schema, String indexName) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM pg_indexes
                WHERE schemaname = ?
                  AND indexname = ?
                """, Integer.class, schema, indexName);
    }

    private String columnValue(JdbcTemplate jdbc, String schema, String table,
                               String column, String property) {
        return jdbc.queryForObject(
                "SELECT " + property + " FROM information_schema.columns "
                        + "WHERE table_schema = ? AND table_name = ? AND column_name = ?",
                String.class, schema, table, column);
    }

    private String columnValue(String schema, String table, String column, String property) {
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             var result = statement.executeQuery("""
                     SELECT %s
                     FROM information_schema.columns
                     WHERE table_schema = '%s'
                       AND table_name = '%s'
                       AND column_name = '%s'
                     """.formatted(property, schema, table, column))) {
            return result.next() ? result.getString(1) : null;
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private String queryString(String schema, String sql) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            try (var result = statement.executeQuery(sql)) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private String schemaStructureSnapshot(String schema) throws SQLException {
        List<String> columns;
        List<String> constraints;
        List<String> indexes;
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            columns = queryList(statement, """
                    SELECT table_name || ':' || column_name || ':' || udt_name || ':'
                           || COALESCE(character_maximum_length::text, '-') || ':'
                           || is_nullable || ':' || COALESCE(column_default, '-') || ':'
                           || is_identity
                    FROM information_schema.columns
                    WHERE table_schema = '%s'
                    ORDER BY table_name, ordinal_position
                    """.formatted(schema));
            constraints = queryList(statement, """
                    SELECT table_row.relname || ':' || constraint_row.conname || ':'
                           || constraint_row.contype::TEXT || ':'
                           || pg_get_constraintdef(constraint_row.oid) || ':'
                           || constraint_row.convalidated
                    FROM pg_constraint constraint_row
                    JOIN pg_class table_row ON table_row.oid = constraint_row.conrelid
                    JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
                    WHERE schema_row.nspname = '%s'
                    ORDER BY table_row.relname, constraint_row.conname
                    """.formatted(schema));
            indexes = queryList(statement, """
                    SELECT tablename || ':' || indexname || ':' || indexdef
                    FROM pg_indexes
                    WHERE schemaname = '%s'
                    ORDER BY tablename, indexname
                    """.formatted(schema));
        }
        return columns + "|" + constraints + "|" + indexes;
    }

    private String schemaDataSnapshot(String schema) throws SQLException {
        List<String> rows = new java.util.ArrayList<>();
        try (Connection connection = connection();
             Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            for (String table : List.of("notification_logs", "saga_command_inbox", "users", "outbox")) {
                boolean tableExists;
                try (var exists = statement.executeQuery(
                        "SELECT to_regclass('" + table + "') IS NOT NULL")) {
                    exists.next();
                    tableExists = exists.getBoolean(1);
                }
                if (tableExists) {
                    rows.addAll(queryList(statement, """
                            SELECT '%s:' || to_jsonb(row_value)::text
                            FROM %s row_value
                            ORDER BY to_jsonb(row_value)::text
                            """.formatted(table, table)));
                }
            }
        }
        return rows.toString();
    }

    private List<String> queryList(Statement statement, String sql) throws SQLException {
        try (var result = statement.executeQuery(sql)) {
            List<String> values = new java.util.ArrayList<>();
            while (result.next()) {
                values.add(result.getString(1));
            }
            return values;
        }
    }

    private boolean hasFlywayHistory(String schema) throws SQLException {
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             var result = statement.executeQuery(
                     "SELECT to_regclass('" + schema + ".flyway_schema_history')")) {
            result.next();
            return result.getString(1) != null;
        }
    }

    private Connection connection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private String messages(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }
}
