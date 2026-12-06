package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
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
    void reservesThenSendsAndPublishesOneOutboxResponse() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-1",
                UUID.randomUUID().toString(),
                "user@example.test",
                "User");
        when(emailNotificationService.sendSync(any())).thenReturn(true);
        doAnswer(invocation -> {
            NotificationLog reservation = invocation.getArgument(0);
            assertEquals("correlation-1", reservation.getCorrelationId());
            assertEquals(NotificationLog.NotificationStatus.PENDING, reservation.getStatus());
            return null;
        }).when(deliveryStateService).reserve(any(NotificationLog.class));

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService).reserve(any(NotificationLog.class));
        verify(emailNotificationService).sendSync(any());
        verify(deliveryStateService).recordOutcome(
                "correlation-1", NotificationLog.NotificationStatus.SENT, null);
        verify(outboxEventRepository).save(any(OutboxEvent.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void duplicateDeliveryDoesNotSendEmailAgain() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-duplicate",
                UUID.randomUUID().toString(),
                "user@example.test",
                "User");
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
    void missingCorrelationIdIsAcknowledgedWithoutSideEffects() {
        NotificationCommandEvent event = new NotificationCommandEvent(
                null,
                UUID.randomUUID().toString(),
                "user@example.test",
                "User");

        consumer.handleSendNotification(event, acknowledgment);

        verify(deliveryStateService, never()).reserve(any());
        verify(emailNotificationService, never()).sendSync(any());
        verify(outboxEventRepository, never()).save(any());
        verify(acknowledgment).acknowledge();
    }
}
