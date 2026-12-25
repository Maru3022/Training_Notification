package com.example.training_notification.saga;

import com.example.training_notification.dto.CompensationEvent;
import com.example.training_notification.dto.NotificationCommandEvent;
import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationResponseEvent;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.example.training_notification.saga.outbox.OutboxEvent;
import com.example.training_notification.saga.outbox.OutboxEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationSagaConsumer {

    private final NotificationLogRepository notificationLogRepository;
    private final EmailNotificationService emailNotificationService;
    private final NotificationDeliveryStateService deliveryStateService;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "saga.notification.send", containerFactory = "notificationKafkaListenerContainerFactory", groupId = "training-notification-saga")
    @Transactional
    public void handleSendNotification(NotificationCommandEvent event, Acknowledgment ack) {
        String correlationId = event.getCorrelationId();
        String userId = event.getUserId();
        log.info("Received saga.notification.send for correlationId={} userId={}", correlationId, userId);

        if (correlationId == null || correlationId.isBlank()) {
            log.warn("Rejected saga notification with missing correlationId");
            ack.acknowledge();
            return;
        }

        boolean hasEmail = event.getEmail() != null && !event.getEmail().isBlank();
        NotificationLog reservation = new NotificationLog();
        reservation.setCorrelationId(correlationId);
        reservation.setUserId(parseUuid(userId));
        reservation.setStatus(NotificationLog.NotificationStatus.PENDING);
        reservation.setType(hasEmail ? NotificationType.EMAIL : NotificationType.PUSH);
        if (hasEmail) {
            reservation.setEmail(event.getEmail());
        }

        try {
            // Commit the reservation before the external email side effect.
            deliveryStateService.reserve(reservation);
        } catch (DataIntegrityViolationException ex) {
            Optional<NotificationLog> existing = deliveryStateService.findByCorrelationId(correlationId);
            if (existing.isEmpty()) {
                throw ex;
            }
            if (existing.get().getStatus() == NotificationLog.NotificationStatus.PENDING) {
                // A previous attempt may have sent the email before it stopped.
                // Do not resend; leave the record for the recovery process.
                throw new IllegalStateException(
                        "Notification delivery is already reserved and its outcome is pending", ex);
            }
            log.info("Idempotent skip: notification already completed correlationId={} status={}",
                    correlationId, existing.get().getStatus());
            ack.acknowledge();
            return;
        }

        boolean success = false;
        NotificationLog.NotificationStatus outcome;
        String errorMessage = null;

        if (!hasEmail) {
            outcome = NotificationLog.NotificationStatus.FAILED;
            errorMessage = "No email address was supplied";
        } else {
            NotificationRequest request = new NotificationRequest(
                    event.getEmail(),
                    "Hello, " + (event.getFirstName() != null ? event.getFirstName() : "user") + "!",
                    NotificationType.EMAIL);
            try {
                success = emailNotificationService.sendSync(request);
                if (success) {
                    outcome = NotificationLog.NotificationStatus.SENT;
                } else {
                    outcome = NotificationLog.NotificationStatus.UNKNOWN;
                    errorMessage = "Email provider did not confirm delivery";
                }
            } catch (Exception ex) {
                outcome = NotificationLog.NotificationStatus.UNKNOWN;
                errorMessage = "Email delivery outcome is unknown: " + ex.getMessage();
                log.error("Email delivery outcome is unknown correlationId={}: {}",
                        correlationId, ex.getMessage(), ex);
            }
        }

        // Outcome and response outbox row share the listener's database transaction.
        deliveryStateService.recordOutcome(correlationId, outcome, errorMessage);
        persistResponse(correlationId,
                new NotificationResponseEvent(correlationId, userId, success, errorMessage));

        // MANUAL ack mode commits the offset after this transactional method returns.
        ack.acknowledge();
    }

    @KafkaListener(topics = "saga.notification.compensate", containerFactory = "compensationKafkaListenerContainerFactory", groupId = "training-notification-saga")
    @Transactional
    public void handleCompensation(CompensationEvent event, Acknowledgment ack) {
        String correlationId = event.getCorrelationId();
        String userId = event.getUserId();
        log.info("Received saga.notification.compensate for correlationId={} userId={}", correlationId, userId);

        if (correlationId == null || correlationId.isBlank()) {
            ack.acknowledge();
            return;
        }

        Optional<NotificationLog> maybe = notificationLogRepository.findByCorrelationId(correlationId);
        if (maybe.isPresent()) {
            NotificationLog entry = maybe.get();
            if (entry.getStatus() != NotificationLog.NotificationStatus.CANCELLED) {
                entry.setStatus(NotificationLog.NotificationStatus.CANCELLED);
                notificationLogRepository.save(entry);
                log.info("Marked notification CANCELLED correlationId={} userId={}", correlationId, userId);
            } else {
                log.info("Notification already CANCELLED correlationId={} userId={}", correlationId, userId);
            }
        } else {
            log.info("No notification log found to cancel correlationId={} userId={}", correlationId, userId);
        }

        ack.acknowledge();
    }

    private void persistResponse(String correlationId, NotificationResponseEvent response) {
        try {
            OutboxEvent event = new OutboxEvent();
            event.setTopic("saga.notification.response");
            event.setKey(correlationId);
            event.setPayload(objectMapper.writeValueAsString(response));
            outboxEventRepository.save(event);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist notification response outbox event", ex);
        }
    }

    private java.util.UUID parseUuid(String value) {
        try {
            return value == null ? null : java.util.UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
