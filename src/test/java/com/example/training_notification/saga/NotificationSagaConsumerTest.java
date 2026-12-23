package com.example.training_notification.saga;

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

import static org.junit.jupiter.api.Assertions.assertThrows;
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
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        NotificationCommandPayloadParser parser = new NotificationCommandPayloadParser(objectMapper);
        consumer = new NotificationSagaConsumer(
                notificationLogRepository, emailNotificationService, deliveryStateService, parser);
    }

    @Test
    void persistsRecoveryPayloadBeforeSending() throws Exception {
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

        consumer.handleSendNotification(objectMapper.writeValueAsString(event), acknowledgment);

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
    void duplicateDeliveryDoesNotSendEmailAgain() throws Exception {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-duplicate", UUID.randomUUID().toString(), "user@example.test", "User");
        NotificationLog existing = new NotificationLog();
        existing.setCorrelationId("correlation-duplicate");
        existing.setStatus(NotificationLog.NotificationStatus.SENT);
        doThrow(new DataIntegrityViolationException("duplicate"))
                .when(deliveryStateService).reserve(any(NotificationLog.class));
        when(deliveryStateService.findByCorrelationId("correlation-duplicate"))
                .thenReturn(Optional.of(existing));

        consumer.handleSendNotification(objectMapper.writeValueAsString(event), acknowledgment);

        verify(emailNotificationService, never()).sendDetailed(any());
        verify(deliveryStateService, never()).recordOutcome(any(),
                any(EmailNotificationService.EmailDeliveryResult.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void malformedEventIsNotSilentlyAcknowledged() {
        String payload = "{\"userId\":\"user-1\",\"email\":\"user@example.test\"}";

        assertThrows(IllegalArgumentException.class,
                () -> consumer.handleSendNotification(payload, acknowledgment));

        verifyNoInteractions(deliveryStateService, emailNotificationService, acknowledgment);
    }

    @Test
    void retryableAttemptIsPersistedAndOriginalKafkaRecordAcknowledged() throws Exception {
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

        consumer.handleSendNotification(objectMapper.writeValueAsString(event), acknowledgment);

        verify(deliveryStateService).recordOutcome("correlation-retry", temporaryFailure);
        verify(acknowledgment).acknowledge();
    }
}
