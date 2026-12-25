package com.example.training_notification.saga;

import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.saga.outbox.OutboxEvent;
import com.example.training_notification.saga.outbox.OutboxEventRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SagaNotificationCommandListenerTest {

    @Mock
    private EmailNotificationService emailNotificationService;

    @Mock
    private NotificationLogRepository notificationLogRepository;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private SagaCommandInbox commandInbox;

    @Mock
    private NotificationDeliveryStateService deliveryStateService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SagaNotificationCommandListener listener;

    @BeforeEach
    void setUp() {
        listener = new SagaNotificationCommandListener(
                emailNotificationService,
                notificationLogRepository,
                outboxEventRepository,
                objectMapper,
                commandInbox,
                deliveryStateService);
    }

    @Test
    void reportsCompensationFailureWithoutPretendingEmailCanBeReversed() throws Exception {
        SagaCommandEvent command = rollbackCommand(Map.of("email", "user@example.test"));
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));

        listener.onCommand(command);

        SagaResponseEvent response = savedResponse();
        assertEquals("FAILED", response.getStatus());
        assertEquals("NON_COMPENSATABLE", response.getErrorCode());
        assertEquals("COMPENSATE", response.getOperation());
        verify(emailNotificationService, never()).sendSync(any());
        verify(commandInbox).complete(eq(command.getCommandId()), any());
    }

    @Test
    void reportsCompensationFailureWithoutRequiringRecipientData() throws Exception {
        SagaCommandEvent command = rollbackCommand(Map.of());
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));

        listener.onCommand(command);

        SagaResponseEvent response = savedResponse();
        assertEquals("FAILED", response.getStatus());
        assertEquals("NON_COMPENSATABLE", response.getErrorCode());
        verify(emailNotificationService, never()).sendSync(any());
    }

    @Test
    void rejectsInvalidUserIdBeforeSendingEmail() throws Exception {
        SagaCommandEvent command = executeCommand(Map.of(
                "email", "user@example.test",
                "username", "User",
                "userId", "not-a-uuid"));
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));

        listener.onCommand(command);

        assertEquals("FAILED", savedResponse().getStatus());
        verify(emailNotificationService, never()).sendSync(any());
        verify(deliveryStateService, never()).reserve(any());
    }

    @Test
    void rejectsLegacyCommandWithoutStableEventId() throws Exception {
        SagaCommandEvent command = executeCommand(Map.of(
                "email", "user@example.test",
                "username", "User",
                "userId", UUID.randomUUID().toString()));
        command.setCommandId(null);
        command.setOperation(null);
        command.setEventVersion(null);
        command.setEventId(null);
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(false, false, null));

        listener.onCommand(command);

        assertEquals("FAILED", savedResponse().getStatus());
        verify(deliveryStateService, never()).reserve(any());
        verify(emailNotificationService, never()).sendSync(any());
    }

    @Test
    void recordsSuccessfulEmailDeliveryMetadata() throws Exception {
        String userId = UUID.randomUUID().toString();
        SagaCommandEvent command = executeCommand(Map.of(
                "email", "user@example.test",
                "username", "User",
                "userId", userId));
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));
        when(emailNotificationService.sendSync(any())).thenReturn(true);

        listener.onCommand(command);

        assertEquals("SUCCESS", savedResponse().getStatus());
        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(deliveryStateService).reserve(logCaptor.capture());
        NotificationLog logEntry = logCaptor.getValue();
        assertEquals(command.getCommandId(), logEntry.getCorrelationId());
        assertEquals(UUID.fromString(userId), logEntry.getUserId());
        assertEquals("user@example.test", logEntry.getEmail());
        assertEquals(com.example.training_notification.dto.NotificationType.EMAIL, logEntry.getType());
        assertEquals(NotificationLog.NotificationStatus.PENDING, logEntry.getStatus());
        assertNull(logEntry.getErrorMessage());
        verify(deliveryStateService).recordLegacyOutcome(
                command.getCommandId(), NotificationLog.NotificationStatus.SENT, null);
        var ordered = inOrder(deliveryStateService, emailNotificationService);
        ordered.verify(deliveryStateService).reserve(any());
        ordered.verify(emailNotificationService).sendSync(any());
        ordered.verify(deliveryStateService).recordLegacyOutcome(
                command.getCommandId(), NotificationLog.NotificationStatus.SENT, null);
    }

    @Test
    void recordsFailedEmailDeliveryMetadata() throws Exception {
        String userId = UUID.randomUUID().toString();
        SagaCommandEvent command = executeCommand(Map.of(
                "email", "user@example.test",
                "username", "User",
                "userId", userId));
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));
        when(emailNotificationService.sendSync(any())).thenReturn(false);

        listener.onCommand(command);

        assertEquals("FAILED", savedResponse().getStatus());
        ArgumentCaptor<NotificationLog> logCaptor = ArgumentCaptor.forClass(NotificationLog.class);
        verify(deliveryStateService).reserve(logCaptor.capture());
        assertEquals(NotificationLog.NotificationStatus.PENDING, logCaptor.getValue().getStatus());
        verify(deliveryStateService).recordLegacyOutcome(
                command.getCommandId(),
                NotificationLog.NotificationStatus.UNKNOWN,
                "SMTP outcome is unknown; automatic retry was not attempted");
        SagaResponseEvent response = savedResponse();
        assertEquals("UNKNOWN", response.getData().get("deliveryStatus"));
    }

    @Test
    void doesNotRetryWhenAnEarlierDeliveryReservationExists() throws Exception {
        SagaCommandEvent command = executeCommand(Map.of(
                "email", "user@example.test",
                "username", "User",
                "userId", UUID.randomUUID().toString()));
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));
        doThrow(new DataIntegrityViolationException("duplicate correlation"))
                .when(deliveryStateService).reserve(any());
        NotificationLog existing = new NotificationLog();
        existing.setStatus(NotificationLog.NotificationStatus.PENDING);
        when(deliveryStateService.findByCorrelationId(command.getCommandId()))
                .thenReturn(Optional.of(existing));

        listener.onCommand(command);

        SagaResponseEvent response = savedResponse();
        assertEquals("FAILED", response.getStatus());
        assertEquals("PENDING", response.getData().get("deliveryStatus"));
        verify(emailNotificationService, never()).sendSync(any());
        verify(deliveryStateService, never()).recordLegacyOutcome(any(), any(), any());
    }

    @Test
    void replaysSuccessForPreviouslySentOperationWithoutResending() throws Exception {
        SagaCommandEvent command = executeCommand(Map.of(
                "email", "user@example.test",
                "username", "User",
                "userId", UUID.randomUUID().toString()));
        when(commandInbox.claim(command, "NOTIFICATION"))
                .thenReturn(new SagaCommandInbox.Claim(true, false, null));
        doThrow(new DataIntegrityViolationException("duplicate correlation"))
                .when(deliveryStateService).reserve(any());
        NotificationLog existing = new NotificationLog();
        existing.setStatus(NotificationLog.NotificationStatus.SENT);
        when(deliveryStateService.findByCorrelationId(command.getCommandId()))
                .thenReturn(Optional.of(existing));

        listener.onCommand(command);

        assertEquals("SUCCESS", savedResponse().getStatus());
        verify(emailNotificationService, never()).sendSync(any());
        verify(deliveryStateService, never()).recordLegacyOutcome(any(), any(), any());
    }

    private SagaCommandEvent executeCommand(Map<String, Object> data) {
        SagaCommandEvent command = new SagaCommandEvent();
        command.setEventId(UUID.randomUUID().toString());
        command.setSagaId("temporal-operation-1");
        command.setStep("NOTIFICATION");
        command.setStatus("EXECUTE");
        command.setOperation("EXECUTE");
        command.setCommandId("temporal-operation-1:NOTIFICATION:EXECUTE");
        command.setEventVersion(1);
        command.setData(data);
        return command;
    }

    private SagaCommandEvent rollbackCommand(Map<String, Object> data) {
        SagaCommandEvent command = new SagaCommandEvent();
        command.setEventId(UUID.randomUUID().toString());
        command.setSagaId("temporal-operation-1");
        command.setStep("NOTIFICATION");
        command.setStatus("ROLLBACK");
        command.setOperation("COMPENSATE");
        command.setCommandId("temporal-operation-1:NOTIFICATION:ROLLBACK");
        command.setEventVersion(1);
        command.setData(data);
        return command;
    }

    private SagaResponseEvent savedResponse() throws Exception {
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(captor.capture());
        return objectMapper.readValue(captor.getValue().getPayload(), SagaResponseEvent.class);
    }
}
