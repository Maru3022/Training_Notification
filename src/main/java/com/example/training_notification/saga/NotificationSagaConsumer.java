package com.example.training_notification.saga;

import com.example.training_notification.dto.CompensationEvent;
import com.example.training_notification.dto.NotificationCommandEvent;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.databind.JsonNode;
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
    public void handleSendNotification(String payload, Acknowledgment ack) {
        try {
            NotificationCommandEvent event = parseNotificationEvent(payload);
            handleSendNotification(event, ack);
        } catch (Exception e) {
            log.error("Failed to parse saga.notification.send payload; payloadLength={}",
                    payload == null ? 0 : payload.length(), e);
            throw new IllegalArgumentException("Invalid saga.notification.send payload", e);
        }
    }

    void handleSendNotification(NotificationCommandEvent event, Acknowledgment ack) {
        if (event == null) {
            ack.acknowledge();
            log.warn("Rejected null saga notification event");
            return;
        }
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

    private NotificationCommandEvent parseNotificationEvent(String payload) throws Exception {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Notification payload is empty");
        }
        JsonNode root = objectMapper.readTree(payload);
        JsonNode data = root.has("data") && root.get("data").isObject() ? root.get("data") : root;
        NotificationCommandEvent event = new NotificationCommandEvent();
        event.setCorrelationId(firstText(data, "correlationId", "eventId", "correlation_id", "event_id"));
        event.setUserId(firstText(data, "userId", "user_id"));
        event.setEmail(firstText(data, "email", "userEmail", "user_email"));
        event.setFirstName(firstText(data, "firstName", "fullName", "username", "name"));
        return event;
    }

    private String firstText(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && !value.isNull() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    @KafkaListener(topics = "saga.notification.compensate", containerFactory = "compensationKafkaListenerContainerFactory", groupId = "training-notification-saga")
    @Transactional
    public void handleCompensation(CompensationEvent event, Acknowledgment ack) {
        String correlationId = event.getCorrelationId();
        String userId = event.getUserId();
        log.info("Received saga.notification.compensate for correlationId={} userId={}", correlationId, userId);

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

    private UUID parseUuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}