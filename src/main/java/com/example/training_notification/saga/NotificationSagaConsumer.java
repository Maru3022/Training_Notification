package com.example.training_notification.saga;

import com.example.training_notification.dto.CompensationEvent;
import com.example.training_notification.dto.NotificationCommandEvent;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationSagaConsumer {

    private final NotificationLogRepository notificationLogRepository;
    private final EmailNotificationService emailNotificationService;
    private final NotificationDeliveryStateService deliveryStateService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "saga.notification.send", containerFactory = "notificationRawKafkaListenerContainerFactory", groupId = "training-notification-saga")
    public void handleSendNotificationPayload(String payload, Acknowledgment ack) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Notification command payload is empty");
        }
        final NotificationCommandEvent event;
        try {
            event = objectMapper.readValue(payload, NotificationCommandEvent.class);
        } catch (JsonProcessingException ex) {
            log.warn("Rejected malformed saga.notification.send payload ({} characters)", payload.length());
            throw new IllegalArgumentException("Malformed saga.notification.send payload", ex);
        }
        if (event == null) {
            throw new IllegalArgumentException("Notification command payload resolved to null");
        }
        handleSendNotification(event, ack);
    }

    public void handleSendNotification(NotificationCommandEvent event, Acknowledgment ack) {
        String correlationId = event.getCorrelationId();
        String userId = event.getUserId();
        log.info("Received saga.notification.send for correlationId={} userId={}", correlationId, userId);

        if (correlationId == null || correlationId.isBlank()) {
            ack.acknowledge();
            log.warn("Rejected saga notification with missing correlationId");
            return;
        }

        NotificationLog logEntry = new NotificationLog();
        logEntry.setCorrelationId(correlationId);
        logEntry.setUserId(parseUuid(userId));
        logEntry.setEmail(event.getEmail());
        logEntry.setType(com.example.training_notification.dto.NotificationType.EMAIL);
        logEntry.setMessage("Hello, " + (event.getFirstName() != null ? event.getFirstName() : "user") + "!");
        logEntry.setStatus(NotificationLog.NotificationStatus.PENDING);
        try {
            deliveryStateService.reserve(logEntry);
        } catch (DataIntegrityViolationException e) {
            Optional<NotificationLog> existing = deliveryStateService.findByCorrelationId(correlationId);
            if (existing.isPresent()) {
                log.info("Idempotent skip: notification already claimed correlationId={} status={}",
                        correlationId, existing.get().getStatus());
                ack.acknowledge();
                return;
            }
            throw e;
        }

        Optional<NotificationLog> claimed = deliveryStateService.startAttempt(correlationId, LocalDateTime.now());
        if (claimed.isPresent()) {
            NotificationLog delivery = claimed.get();
            EmailNotificationService.EmailDeliveryResult result;
            if (delivery.getEmail() == null || delivery.getEmail().isBlank()) {
                result = EmailNotificationService.EmailDeliveryResult.failed(
                        EmailNotificationService.EmailErrorKind.PERMANENT, "Missing recipient email");
            } else {
                result = emailNotificationService.sendDetailed(new com.example.training_notification.dto.NotificationRequest(
                        delivery.getEmail(), delivery.getMessage(), delivery.getType()));
            }
            deliveryStateService.recordOutcome(correlationId, result);
        }

        ack.acknowledge();
        log.info("Processed saga.notification.send correlationId={} userId={}", correlationId, userId);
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
        Optional<NotificationLog> maybe = notificationLogRepository.findByCorrelationIdForUpdate(correlationId);
        if (maybe.isPresent()) {
            NotificationLog entry = maybe.get();
            if (entry.getStatus() == NotificationLog.NotificationStatus.PENDING) {
                entry.setStatus(NotificationLog.NotificationStatus.CANCELLED);
                notificationLogRepository.save(entry);
                log.info("Cancelled notification before delivery started correlationId={} userId={}",
                        correlationId, userId);
            } else if (entry.getStatus() == NotificationLog.NotificationStatus.PROCESSING) {
                log.warn("Cannot cancel notification while external delivery is in progress; outcome will be resolved correlationId={}",
                        correlationId);
            } else if (entry.getStatus() == NotificationLog.NotificationStatus.SENT) {
                log.warn("Cannot cancel notification already sent correlationId={} userId={}", correlationId, userId);
            } else {
                log.info("Notification is already terminal; compensation does not overwrite status correlationId={} status={}",
                        correlationId, entry.getStatus());
            }
        } else {
            log.info("No notification log found to cancel correlationId={} userId={}", correlationId, userId);
        }

        ack.acknowledge();
    }

    private UUID parseUuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
