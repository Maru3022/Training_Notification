package com.example.training_notification.saga;

import com.example.training_notification.dto.CompensationEvent;
import com.example.training_notification.dto.NotificationCommandEvent;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
    private Acknowledgment acknowledgment;

    private NotificationSagaConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new NotificationSagaConsumer(
                notificationLogRepository, emailNotificationService, deliveryStateService, new ObjectMapper());
    }

    @Test
    void persistsRecoveryPayloadBeforeSending() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-1", UUID.randomUUID().toString(), "user@example.test", "User");
        NotificationLog claimed = new NotificationLog();
        claimed.setCorrelationId("correlation-1");
        claimed.setEmail("user@example.test");
        claimed.setMessage("Hello, User!");
        claimed.setType(com.example.training_notification.dto.NotificationType.EMAIL);
        when(deliveryStateService.startAttempt(eq("correlation-1"), any())).thenReturn(Optional.of(claimed));
        when(emailNotificationService.sendDetailed(any()))
                .thenReturn(EmailNotificationService.EmailDeliveryResult.success());

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService).reserve(argThat(reservation ->
                "user@example.test".equals(reservation.getEmail())
                        && "Hello, User!".equals(reservation.getMessage())
                        && reservation.getStatus() == NotificationLog.NotificationStatus.PENDING));
        verify(emailNotificationService).sendDetailed(any());
        verify(deliveryStateService).recordOutcome(
                "correlation-1", EmailNotificationService.EmailDeliveryResult.success());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void duplicateDeliveryDoesNotSendEmailAgain() {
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

        verify(emailNotificationService, never()).sendDetailed(any());
        verify(deliveryStateService, never()).recordOutcome(any(), any(EmailNotificationService.EmailDeliveryResult.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void missingCorrelationIdIsAcknowledgedWithoutSideEffects() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                null, UUID.randomUUID().toString(), "user@example.test", "User");

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService, never()).reserve(any());
        verify(emailNotificationService, never()).sendDetailed(any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void retryableAttemptIsPersistedAndOriginalKafkaRecordAcknowledged() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-retry", UUID.randomUUID().toString(), "user@example.test", "User");
        NotificationLog claimed = new NotificationLog();
        claimed.setCorrelationId("correlation-retry");
        claimed.setEmail("user@example.test");
        claimed.setMessage("Hello, User!");
        claimed.setType(com.example.training_notification.dto.NotificationType.EMAIL);
        when(deliveryStateService.startAttempt(eq("correlation-retry"), any())).thenReturn(Optional.of(claimed));
        EmailNotificationService.EmailDeliveryResult temporaryFailure =
                EmailNotificationService.EmailDeliveryResult.failed(
                        EmailNotificationService.EmailErrorKind.TEMPORARY, "SMTP connection refused");
        when(emailNotificationService.sendDetailed(any())).thenReturn(temporaryFailure);

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService).recordOutcome("correlation-retry", temporaryFailure);
        verify(acknowledgment).acknowledge();
    }

    @Test
    void rawSagaJsonSupportsEventIdAndFullNameAliases() {
        String payload = """
                {
                  "eventId": "saga-event-123",
                  "userId": "9fa5556a-2e6f-4a48-986d-6f8de7c1f111",
                  "email": "recipient@example.test",
                  "fullName": "Saga User",
                  "success": true
                }
                """;
        NotificationLog claimed = new NotificationLog();
        claimed.setCorrelationId("saga-event-123");
        claimed.setEmail("recipient@example.test");
        claimed.setMessage("Hello, Saga User!");
        claimed.setType(com.example.training_notification.dto.NotificationType.EMAIL);
        when(deliveryStateService.startAttempt(eq("saga-event-123"), any())).thenReturn(Optional.of(claimed));
        when(emailNotificationService.sendDetailed(any()))
                .thenReturn(EmailNotificationService.EmailDeliveryResult.success());

        consumer.handleSendNotificationPayload(payload, acknowledgment);

        verify(deliveryStateService).reserve(argThat(reservation ->
                "saga-event-123".equals(reservation.getCorrelationId())
                        && "recipient@example.test".equals(reservation.getEmail())
                        && "Hello, Saga User!".equals(reservation.getMessage())));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void malformedRawSagaJsonIsRetriedAndNotAcknowledged() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> consumer.handleSendNotificationPayload("{not-json", acknowledgment));

        verifyNoInteractions(deliveryStateService, emailNotificationService);
        verify(acknowledgment, never()).acknowledge();
    }
}
