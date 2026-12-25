package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.saga.outbox.OutboxEvent;
import com.example.training_notification.saga.outbox.OutboxEventRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.support.Acknowledgment;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NotificationSagaConsumerTest {

    @Mock
    private NotificationLogRepository notificationLogRepository;
    @Mock
    private EmailNotificationService emailNotificationService;
    @Mock
    private NotificationDeliveryStateService deliveryStateService;
    @Mock
    private OutboxEventRepository outboxEventRepository;
    @Mock
    private Acknowledgment acknowledgment;

    private NotificationSagaConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new NotificationSagaConsumer(
                notificationLogRepository,
                emailNotificationService,
                deliveryStateService,
                outboxEventRepository,
                new ObjectMapper());
    }

    @Test
    void reservesCompletePendingRecordThenSendsAndPersistsOneOutboxResponse() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-1", UUID.randomUUID().toString(), "user@example.test", "User");
        when(emailNotificationService.sendSync(any())).thenReturn(true);
        doAnswer(invocation -> {
            NotificationLog reservation = invocation.getArgument(0);
            assertEquals("correlation-1", reservation.getCorrelationId());
            assertEquals(NotificationLog.NotificationStatus.PENDING, reservation.getStatus());
            assertEquals("user@example.test", reservation.getEmail());
            assertEquals(NotificationType.EMAIL, reservation.getType());
            return null;
        }).when(deliveryStateService).reserve(any(NotificationLog.class));

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService).recordOutcome(
                "correlation-1", NotificationLog.NotificationStatus.SENT, null);
        verify(outboxEventRepository).save(any(OutboxEvent.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void duplicateCompletedDeliveryDoesNotSendEmailAgain() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-duplicate", UUID.randomUUID().toString(), "user@example.test", "User");
        NotificationLog existing = new NotificationLog();
        existing.setCorrelationId("correlation-duplicate");
        existing.setStatus(NotificationLog.NotificationStatus.SENT);
        doThrow(new DataIntegrityViolationException("duplicate"))
                .when(deliveryStateService).reserve(any(NotificationLog.class));
        when(deliveryStateService.findByCorrelationId("correlation-duplicate"))
                .thenReturn(Optional.of(existing));

        consumer.handleSendNotification(event, acknowledgment);

        verify(emailNotificationService, never()).sendSync(any());
        verify(deliveryStateService, never()).recordOutcome(any(), any(), any());
        verify(outboxEventRepository, never()).save(any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void duplicatePendingDeliveryIsRetriedInsteadOfAcknowledgedOrResent() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-pending", UUID.randomUUID().toString(), "user@example.test", "User");
        NotificationLog existing = new NotificationLog();
        existing.setCorrelationId("correlation-pending");
        existing.setStatus(NotificationLog.NotificationStatus.PENDING);
        doThrow(new DataIntegrityViolationException("duplicate"))
                .when(deliveryStateService).reserve(any(NotificationLog.class));
        when(deliveryStateService.findByCorrelationId("correlation-pending"))
                .thenReturn(Optional.of(existing));

        assertThrows(IllegalStateException.class, () -> consumer.handleSendNotification(event, acknowledgment));

        verify(emailNotificationService, never()).sendSync(any());
        verify(deliveryStateService, never()).recordOutcome(any(), any(), any());
        verify(outboxEventRepository, never()).save(any());
        verify(acknowledgment, never()).acknowledge();
    }

    @Test
    void missingEmailIsRecordedAsFailedWithoutCallingEmailProvider() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-no-email", UUID.randomUUID().toString(), " ", "User");
        doAnswer(invocation -> {
            NotificationLog reservation = invocation.getArgument(0);
            assertEquals(NotificationLog.NotificationStatus.PENDING, reservation.getStatus());
            assertEquals(NotificationType.PUSH, reservation.getType());
            return null;
        }).when(deliveryStateService).reserve(any(NotificationLog.class));

        consumer.handleSendNotification(event, acknowledgment);

        verify(emailNotificationService, never()).sendSync(any());
        verify(deliveryStateService).recordOutcome(
                "correlation-no-email",
                NotificationLog.NotificationStatus.FAILED,
                "No email address was supplied");
        verify(outboxEventRepository).save(any(OutboxEvent.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void missingCorrelationIdIsAcknowledgedWithoutSideEffects() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                null, UUID.randomUUID().toString(), "user@example.test", "User");

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService, never()).reserve(any());
        verify(emailNotificationService, never()).sendSync(any());
        verify(outboxEventRepository, never()).save(any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void emailExceptionIsPersistedAsUnknownAndResponseIsOutboxed() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-unknown", UUID.randomUUID().toString(), "user@example.test", "User");
        when(emailNotificationService.sendSync(any())).thenThrow(new IllegalStateException("SMTP timeout"));

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService).recordOutcome(
                eq("correlation-unknown"),
                eq(NotificationLog.NotificationStatus.UNKNOWN),
                contains("SMTP timeout"));
        verify(outboxEventRepository).save(any(OutboxEvent.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void outboxFailureDoesNotAcknowledgeKafkaMessage() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-outbox-failure", UUID.randomUUID().toString(), "user@example.test", "User");
        when(emailNotificationService.sendSync(any())).thenReturn(true);
        when(outboxEventRepository.save(any(OutboxEvent.class)))
                .thenThrow(new IllegalStateException("database unavailable"));

        assertThrows(IllegalStateException.class, () -> consumer.handleSendNotification(event, acknowledgment));

        verify(deliveryStateService).recordOutcome(
                "correlation-outbox-failure", NotificationLog.NotificationStatus.SENT, null);
        verify(acknowledgment, never()).acknowledge();
    }
}
