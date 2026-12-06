package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class NotificationDeliveryRecoveryServiceTest {

    @Test
    void recoversPersistedPendingDeliveryAfterWorkerRestart() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        EmailNotificationService email = mock(EmailNotificationService.class);
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        NotificationLog pending = delivery(NotificationLog.NotificationStatus.PENDING, 0);
        when(repository.findDuePending(any(), any())).thenReturn(List.of(pending));
        when(state.startAttempt(eq("correlation-1"), any())).thenReturn(Optional.of(pending));
        when(email.sendDetailed(any(NotificationRequest.class)))
                .thenReturn(EmailNotificationService.EmailDeliveryResult.success());

        new NotificationDeliveryRecoveryService(repository, email, state).recoverPendingDeliveries();

        verify(state).startAttempt(eq("correlation-1"), any());
        verify(email).sendDetailed(argThat(request ->
                "user@example.test".equals(request.recipient())
                        && "Persisted delivery content".equals(request.message())));
        verify(state).recordOutcome("correlation-1", EmailNotificationService.EmailDeliveryResult.success());
    }

    @Test
    void staleProcessingDeliveryIsMarkedUnknownWithoutResending() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        EmailNotificationService email = mock(EmailNotificationService.class);
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        NotificationLog stale = delivery(NotificationLog.NotificationStatus.PROCESSING, 1);
        when(repository.findStaleProcessing(any(), any())).thenReturn(List.of(stale));

        new NotificationDeliveryRecoveryService(repository, email, state).recoverPendingDeliveries();

        verify(state).markStaleProcessingUnknown(eq("correlation-1"), any());
        verify(email, never()).sendDetailed(any());
        verify(state, never()).startAttempt(any(), any());
    }

    @Test
    void expiredPendingRetryCanBeClaimedOnlyOnce() {
        NotificationLogRepository repository = mock(NotificationLogRepository.class);
        EmailNotificationService email = mock(EmailNotificationService.class);
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        NotificationLog pending = delivery(NotificationLog.NotificationStatus.PENDING, 1);
        when(repository.findDuePending(any(), any())).thenReturn(List.of(pending));
        when(state.startAttempt(eq("correlation-1"), any())).thenReturn(Optional.empty());

        new NotificationDeliveryRecoveryService(repository, email, state).recoverPendingDeliveries();

        verify(state).startAttempt(eq("correlation-1"), any());
        verify(email, never()).sendDetailed(any());
    }

    private NotificationLog delivery(NotificationLog.NotificationStatus status, Integer attempts) {
        NotificationLog delivery = new NotificationLog();
        delivery.setCorrelationId("correlation-1");
        delivery.setEmail("user@example.test");
        delivery.setMessage("Persisted delivery content");
        delivery.setStatus(status);
        delivery.setAttemptCount(attempts);
        delivery.setLastAttemptAt(LocalDateTime.now().minusMinutes(10));
        return delivery;
    }
}
