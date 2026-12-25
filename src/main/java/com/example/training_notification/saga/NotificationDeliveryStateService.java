package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.example.training_notification.dto.NotificationResponseEvent;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.saga.outbox.OutboxEvent;
import com.example.training_notification.saga.outbox.OutboxEventRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class NotificationDeliveryStateService {

    static final int MAX_ATTEMPTS = 3;
    private static final Duration BASE_RETRY_DELAY = Duration.ofMinutes(1);

    private final NotificationLogRepository notificationLogRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserve(NotificationLog notification) {
        notificationLogRepository.saveAndFlush(notification);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<NotificationLog> findByCorrelationId(String correlationId) {
        return notificationLogRepository.findByCorrelationId(correlationId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<NotificationLog> startAttempt(String correlationId, LocalDateTime now) {
        NotificationLog notification = notificationLogRepository.findByCorrelationIdForUpdate(correlationId)
                .orElseThrow(() -> new IllegalStateException(
                        "Notification delivery reservation disappeared before it could be attempted"));
        if (notification.getStatus() != NotificationLog.NotificationStatus.PENDING
                || (notification.getNextAttemptAt() != null && notification.getNextAttemptAt().isAfter(now))) {
            return Optional.empty();
        }
        int attempts = notification.getAttemptCount() == null ? 0 : notification.getAttemptCount();
        if (attempts >= MAX_ATTEMPTS) {
            fail(notification, "RETRY_EXHAUSTED", "Maximum delivery attempts reached");
            notificationLogRepository.save(notification);
            enqueueResponse(notification);
            return Optional.empty();
        }

        notification.setStatus(NotificationLog.NotificationStatus.PROCESSING);
        notification.setAttemptCount(attempts + 1);
        notification.setLastAttemptAt(now);
        notification.setNextAttemptAt(null);
        notification.setErrorKind(null);
        notification.setErrorMessage(null);
        return Optional.of(notificationLogRepository.saveAndFlush(notification));
    }

    /**
     * Persists the outcome for the legacy saga.notification.command flow.
     * That listener publishes its own saga.command.response message and retries
     * response publication on redelivery, so this path intentionally does not
     * create a saga.notification.response outbox row.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordLegacyOutcome(String correlationId, NotificationLog.NotificationStatus outcome,
                                    String errorMessage) {
        NotificationLog notification = notificationLogRepository.findByCorrelationIdForUpdate(correlationId)
                .orElseThrow(() -> new IllegalStateException(
                        "Notification reservation not found for correlationId=" + correlationId));

        if (notification.getStatus() != NotificationLog.NotificationStatus.PENDING) {
            if (notification.getStatus() == outcome) {
                return;
            }
            throw new IllegalStateException("Cannot overwrite legacy notification outcome for correlationId="
                    + correlationId + " status=" + notification.getStatus());
        }

        notification.setStatus(outcome);
        notification.setErrorMessage(errorMessage);
        notification.setLastAttemptAt(LocalDateTime.now());
        notification.setNextAttemptAt(null);
        if (outcome == NotificationLog.NotificationStatus.SENT) {
            notification.setSentAt(LocalDateTime.now());
        }
        notificationLogRepository.save(notification);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordOutcome(String correlationId, EmailNotificationService.EmailDeliveryResult result) {
        NotificationLog notification = notificationLogRepository.findByCorrelationIdForUpdate(correlationId)
                .orElseThrow(() -> new IllegalStateException(
                        "Notification delivery reservation disappeared before recording its outcome"));
        if (notification.getStatus() != NotificationLog.NotificationStatus.PROCESSING) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        notification.setErrorMessage(result.reason());
        if (result.delivered()) {
            notification.setStatus(NotificationLog.NotificationStatus.SENT);
            notification.setSentAt(now);
            notification.setErrorMessage(null);
            notification.setErrorKind(null);
            notification.setNextAttemptAt(null);
        } else if (result.kind() == EmailNotificationService.EmailErrorKind.PERMANENT) {
            fail(notification, "PERMANENT", result.reason());
        } else if (result.kind() == EmailNotificationService.EmailErrorKind.TEMPORARY
                && notification.getAttemptCount() < MAX_ATTEMPTS) {
            notification.setStatus(NotificationLog.NotificationStatus.PENDING);
            notification.setErrorKind("TEMPORARY");
            notification.setNextAttemptAt(now.plus(BASE_RETRY_DELAY.multipliedBy(notification.getAttemptCount())));
        } else if (result.kind() == EmailNotificationService.EmailErrorKind.TEMPORARY) {
            fail(notification, "RETRY_EXHAUSTED", result.reason());
        } else {
            notification.setStatus(NotificationLog.NotificationStatus.UNKNOWN);
            notification.setErrorKind("INDETERMINATE");
            notification.setNextAttemptAt(null);
        }
        notificationLogRepository.save(notification);
        if (notification.getStatus() != NotificationLog.NotificationStatus.PENDING) {
            enqueueResponse(notification);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markStaleProcessingUnknown(String correlationId, LocalDateTime staleBefore) {
        notificationLogRepository.findByCorrelationIdForUpdate(correlationId).ifPresent(notification -> {
            if (notification.getStatus() == NotificationLog.NotificationStatus.PROCESSING
                    && notification.getLastAttemptAt() != null
                    && !notification.getLastAttemptAt().isAfter(staleBefore)) {
                notification.setStatus(NotificationLog.NotificationStatus.UNKNOWN);
                notification.setErrorKind("INDETERMINATE");
                notification.setErrorMessage(
                        "Delivery worker stopped during external send; outcome unknown, automatic resend suppressed");
                notification.setNextAttemptAt(null);
                notificationLogRepository.save(notification);
                enqueueResponse(notification);
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordDltFailure(NotificationCommandEvent event, String failureReason) {
        Optional<NotificationLog> existing =
                notificationLogRepository.findByCorrelationIdForUpdate(event.getCorrelationId());
        NotificationLog notification = existing.orElseGet(() -> newDltFailure(event));
        if (existing.isEmpty()) {
            notificationLogRepository.save(notification);
            enqueueResponse(notification);
            return;
        }
        if (notification.getStatus() == NotificationLog.NotificationStatus.PROCESSING) {
            notification.setStatus(NotificationLog.NotificationStatus.UNKNOWN);
            notification.setErrorKind("INDETERMINATE");
            notification.setErrorMessage(
                    "Kafka delivery exhausted retries during external send; outcome unknown, "
                            + "automatic resend suppressed. " + failureReason);
            notification.setNextAttemptAt(null);
        } else if (notification.getStatus() == NotificationLog.NotificationStatus.PENDING) {
            notification.setStatus(NotificationLog.NotificationStatus.FAILED);
            notification.setErrorKind("KAFKA_DLT");
            notification.setErrorMessage("Kafka delivery exhausted retries before notification was completed. "
                    + failureReason);
            notification.setNextAttemptAt(null);
        } else {
            return;
        }
        notification.setLastAttemptAt(LocalDateTime.now());
        notificationLogRepository.save(notification);
        enqueueResponse(notification);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean requeueFromDlt(String correlationId) {
        Optional<NotificationLog> found = notificationLogRepository.findByCorrelationIdForUpdate(correlationId);
        if (found.isEmpty()) {
            return false;
        }
        NotificationLog notification = found.get();
        if (notification.getStatus() != NotificationLog.NotificationStatus.FAILED
                || !"KAFKA_DLT".equals(notification.getErrorKind())) {
            return false;
        }
        notification.setStatus(NotificationLog.NotificationStatus.PENDING);
        notification.setErrorKind(null);
        notification.setErrorMessage(null);
        notification.setNextAttemptAt(LocalDateTime.now());
        notificationLogRepository.save(notification);
        return true;
    }

    private NotificationLog newDltFailure(NotificationCommandEvent event) {
        NotificationLog notification = new NotificationLog();
        notification.setCorrelationId(event.getCorrelationId());
        notification.setUserId(parseUuid(event.getUserId()));
        notification.setEmail(event.getEmail());
        notification.setType(com.example.training_notification.dto.NotificationType.EMAIL);
        notification.setMessage("Hello, " + (event.getFirstName() == null ? "user" : event.getFirstName()) + "!");
        notification.setAttemptCount(0);
        notification.setStatus(NotificationLog.NotificationStatus.FAILED);
        notification.setErrorKind("KAFKA_DLT");
        notification.setErrorMessage("Kafka delivery exhausted retries before notification was completed. "
                + "External delivery was not claimed.");
        notification.setLastAttemptAt(LocalDateTime.now());
        return notification;
    }

    private void fail(NotificationLog notification, String kind, String reason) {
        notification.setStatus(NotificationLog.NotificationStatus.FAILED);
        notification.setErrorKind(kind);
        notification.setErrorMessage(reason);
        notification.setNextAttemptAt(null);
    }

    private void enqueueResponse(NotificationLog notification) {
        NotificationResponseEvent response = new NotificationResponseEvent(
                notification.getCorrelationId(),
                notification.getUserId() == null ? null : notification.getUserId().toString(),
                notification.getStatus() == NotificationLog.NotificationStatus.SENT,
                notification.getErrorMessage());
        try {
            OutboxEvent outbox = new OutboxEvent();
            outbox.setTopic("saga.notification.response");
            outbox.setKey(notification.getCorrelationId());
            outbox.setPayload(objectMapper.writeValueAsString(response));
            outboxEventRepository.save(outbox);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize notification response for the outbox", e);
        }
    }

    private UUID parseUuid(String userId) {
        try {
            return userId == null ? null : UUID.fromString(userId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
