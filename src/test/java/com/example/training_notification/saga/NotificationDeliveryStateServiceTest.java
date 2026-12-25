package com.example.training_notification.saga;

import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.saga.outbox.OutboxEvent;
import com.example.training_notification.saga.outbox.OutboxEventRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NotificationDeliveryStateServiceTest {

    @Test
    void temporaryFailureSchedulesRetryAndLaterAttemptCanSucceed() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        NotificationLog delivery = pendingDelivery();
        when(repository.findByCorrelationIdForUpdate("c-1"))
                .thenReturn(Optional.of(delivery), Optional.of(delivery),
                        Optional.of(delivery), Optional.of(delivery));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        NotificationDeliveryStateService state =
                new NotificationDeliveryStateService(repository, outbox, new ObjectMapper());

        state.startAttempt("c-1", LocalDateTime.now()).orElseThrow();
        state.recordOutcome("c-1", EmailNotificationService.EmailDeliveryResult.failed(
                EmailNotificationService.EmailErrorKind.TEMPORARY, "SMTP connection refused"));

        assertEquals(NotificationLog.NotificationStatus.PENDING, delivery.getStatus());
        assertEquals("TEMPORARY", delivery.getErrorKind());
        assertNotNull(delivery.getNextAttemptAt());
        assertEquals(1, delivery.getAttemptCount());
        verify(outbox, never()).save(any());

        state.startAttempt("c-1", delivery.getNextAttemptAt().plusSeconds(1)).orElseThrow();
        state.recordOutcome("c-1", EmailNotificationService.EmailDeliveryResult.success());

        assertEquals(NotificationLog.NotificationStatus.SENT, delivery.getStatus());
        assertEquals(2, delivery.getAttemptCount());
        verify(outbox, times(1)).save(any(OutboxEvent.class));
    }

    @Test
    void permanentFailureIsTerminalAndObservable() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        NotificationLog delivery = pendingDelivery();
        when(repository.findByCorrelationIdForUpdate("c-1")).thenReturn(Optional.of(delivery), Optional.of(delivery));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        NotificationDeliveryStateService state =
                new NotificationDeliveryStateService(repository, outbox, new ObjectMapper());

        state.startAttempt("c-1", LocalDateTime.now()).orElseThrow();
        state.recordOutcome("c-1", EmailNotificationService.EmailDeliveryResult.failed(
                EmailNotificationService.EmailErrorKind.PERMANENT, "Invalid recipient"));

        assertEquals(NotificationLog.NotificationStatus.FAILED, delivery.getStatus());
        assertEquals("PERMANENT", delivery.getErrorKind());
        assertEquals("Invalid recipient", delivery.getErrorMessage());
        assertEquals(1, delivery.getAttemptCount());
        verify(outbox).save(any(OutboxEvent.class));
    }

    @Test
    void indeterminateExternalResultIsNotAutomaticallyRetried() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        NotificationLog delivery = pendingDelivery();
        when(repository.findByCorrelationIdForUpdate("c-1")).thenReturn(Optional.of(delivery), Optional.of(delivery));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        NotificationDeliveryStateService state =
                new NotificationDeliveryStateService(repository, outbox, new ObjectMapper());

        state.startAttempt("c-1", LocalDateTime.now()).orElseThrow();
        state.recordOutcome("c-1", EmailNotificationService.EmailDeliveryResult.failed(
                EmailNotificationService.EmailErrorKind.INDETERMINATE, "SMTP connection lost after send"));

        assertEquals(NotificationLog.NotificationStatus.UNKNOWN, delivery.getStatus());
        assertEquals("INDETERMINATE", delivery.getErrorKind());
        assertEquals("SMTP connection lost after send", delivery.getErrorMessage());
        assertNull(delivery.getNextAttemptAt());
        verify(outbox).save(any(OutboxEvent.class));
    }

    @Test
    void dltFailureCanBeRequeuedOnlyOnceAndKeepsStoredDeliveryPayload() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        NotificationLog delivery = pendingDelivery();
        when(repository.findByCorrelationIdForUpdate("c-1"))
                .thenReturn(Optional.of(delivery), Optional.of(delivery), Optional.of(delivery));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        NotificationDeliveryStateService state =
                new NotificationDeliveryStateService(repository, outbox, new ObjectMapper());

        state.recordDltFailure(new com.example.training_notification.dto.NotificationCommandEvent(
                "c-1", delivery.getUserId().toString(), "changed@example.test", "Changed"),
                "consumer processing failed");

        assertEquals(NotificationLog.NotificationStatus.FAILED, delivery.getStatus());
        assertEquals("KAFKA_DLT", delivery.getErrorKind());
        assertEquals("user@example.test", delivery.getEmail());
        assertEquals("Hello", delivery.getMessage());
        assertTrue(state.requeueFromDlt("c-1"));
        assertFalse(state.requeueFromDlt("c-1"));
        assertEquals(NotificationLog.NotificationStatus.PENDING, delivery.getStatus());
        assertEquals("user@example.test", delivery.getEmail());
    }

    @Test
    void staleProcessingBecomesUnknownAndDltReplayRequiresExplicitEligibleState() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        NotificationLog delivery = pendingDelivery();
        delivery.setStatus(NotificationLog.NotificationStatus.PROCESSING);
        delivery.setLastAttemptAt(LocalDateTime.now().minusMinutes(10));
        when(repository.findByCorrelationIdForUpdate("c-1"))
                .thenReturn(Optional.of(delivery), Optional.of(delivery), Optional.of(delivery));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        NotificationDeliveryStateService state =
                new NotificationDeliveryStateService(repository, outbox, new ObjectMapper());

        state.markStaleProcessingUnknown("c-1", LocalDateTime.now().minusMinutes(5));

        assertEquals(NotificationLog.NotificationStatus.UNKNOWN, delivery.getStatus());
        assertEquals("INDETERMINATE", delivery.getErrorKind());
        assertFalse(state.requeueFromDlt("c-1"));

        delivery.setStatus(NotificationLog.NotificationStatus.FAILED);
        delivery.setErrorKind("KAFKA_DLT");
        assertTrue(state.requeueFromDlt("c-1"));
        assertFalse(state.requeueFromDlt("c-1"));
        assertEquals(NotificationLog.NotificationStatus.PENDING, delivery.getStatus());
    }

    private NotificationLog pendingDelivery() {
        NotificationLog delivery = new NotificationLog();
        delivery.setCorrelationId("c-1");
        delivery.setUserId(java.util.UUID.randomUUID());
        delivery.setEmail("user@example.test");
        delivery.setMessage("Hello");
        delivery.setStatus(NotificationLog.NotificationStatus.PENDING);
        delivery.setAttemptCount(0);
        return delivery;
    }

    @Test
    void legacyOutcomePersistsWithoutCreatingNotificationResponseOutbox() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        OutboxEventRepository outbox = mock(OutboxEventRepository.class);
        NotificationLog delivery = pendingDelivery();
        delivery.setCorrelationId("legacy-correlation");
        when(repository.findByCorrelationIdForUpdate("legacy-correlation"))
                .thenReturn(Optional.of(delivery));
        NotificationDeliveryStateService state =
                new NotificationDeliveryStateService(repository, outbox, new ObjectMapper());

        state.recordLegacyOutcome("legacy-correlation", NotificationLog.NotificationStatus.SENT, null);

        assertEquals(NotificationLog.NotificationStatus.SENT, delivery.getStatus());
        verify(repository).save(delivery);
        verify(outbox, never()).save(any(OutboxEvent.class));
    }
}
