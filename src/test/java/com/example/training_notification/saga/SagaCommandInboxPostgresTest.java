package com.example.training_notification.saga;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class SagaCommandInboxPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("notification_test")
                    .withUsername("fitflow")
                    .withPassword("fitflow-test-placeholder");

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private SagaCommandInbox inbox;
    private TransactionTemplate transactions;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setDriverClassName("org.postgresql.Driver");
        source.setUrl(POSTGRES.getJdbcUrl());
        source.setUsername(POSTGRES.getUsername());
        source.setPassword(POSTGRES.getPassword());
        dataSource = source;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP TABLE IF EXISTS saga_command_inbox");
        jdbc.execute("DROP TABLE IF EXISTS command_business_effect");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V2__create_saga_command_inbox.sql")).execute(dataSource);
        jdbc.execute("CREATE TABLE command_business_effect (saga_id TEXT PRIMARY KEY)");
        inbox = new SagaCommandInbox(jdbc, new ObjectMapper());
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    @Timeout(30)
    void concurrentRedeliveryWaitsForCommitAndReplaysStoredOutcome() throws Exception {
        CountDownLatch firstClaimed = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<SagaCommandInbox.Claim> first = workers.submit(() ->
                    transactions.execute(status -> {
                        SagaCommandInbox.Claim claim = inbox.claim(command(), "NOTIFICATION");
                        jdbc.update("INSERT INTO command_business_effect VALUES (?)", "saga-1");
                        inbox.complete(command().getCommandId(), "{\"status\":\"SUCCESS\"}");
                        firstClaimed.countDown();
                        await(allowCommit);
                        return claim;
                    }));

            assertTrue(firstClaimed.await(5, TimeUnit.SECONDS));
            Future<SagaCommandInbox.Claim> duplicate = workers.submit(() ->
                    transactions.execute(status -> inbox.claim(command(), "NOTIFICATION")));
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> duplicate.get(200, TimeUnit.MILLISECONDS));

            allowCommit.countDown();
            assertFalse(first.get(5, TimeUnit.SECONDS).duplicate());
            SagaCommandInbox.Claim replay = duplicate.get(5, TimeUnit.SECONDS);
            assertTrue(replay.duplicate());
            assertEquals("{\"status\":\"SUCCESS\"}", replay.responsePayload());
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM command_business_effect", Integer.class));
        } finally {
            allowCommit.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void businessEffectAndInboxOutcomeRollbackTogether() {
        assertThrows(IllegalStateException.class, () -> transactions.execute(status -> {
            inbox.claim(command(), "NOTIFICATION");
            jdbc.update("INSERT INTO command_business_effect VALUES (?)", "saga-1");
            inbox.complete(command().getCommandId(), "{\"status\":\"SUCCESS\"}");
            throw new IllegalStateException("rollback");
        }));

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM command_business_effect", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM saga_command_inbox", Integer.class));
    }

    @Test
    void rejectsPayloadAndOperationMismatchForReusedCommandId() {
        transactions.execute(status -> {
            inbox.claim(command(), "NOTIFICATION");
            inbox.complete(command().getCommandId(), "{\"status\":\"SUCCESS\"}");
            return null;
        });

        SagaCommandEvent changedPayload = command();
        changedPayload.setData(Map.of("userId", "different-owner"));
        assertThrows(IllegalStateException.class, () -> inbox.claim(changedPayload, "NOTIFICATION"));

        SagaCommandEvent changedOperation = command();
        changedOperation.setOperation("COMPENSATE");
        assertThrows(IllegalArgumentException.class, () -> inbox.claim(changedOperation, "NOTIFICATION"));
    }

    private SagaCommandEvent command() {
        SagaCommandEvent command = new SagaCommandEvent();
        command.setEventId("event-1");
        command.setSagaId("saga-1");
        command.setStep("NOTIFICATION");
        command.setStatus("EXECUTE");
        command.setData(Map.of("userId", "owner-1"));
        command.setCommandId("saga-1:NOTIFICATION:EXECUTE");
        command.setOperation("EXECUTE");
        command.setEventVersion(1);
        return command;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to commit the first command");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while holding the command transaction", e);
        }
    }
}
