package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.saga.outbox.OutboxEvent;
import com.example.training_notification.saga.outbox.OutboxEventRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class SagaNotificationCommandListener {

    private static final String STEP = "NOTIFICATION";

    private final EmailNotificationService emailNotificationService;
    private final NotificationLogRepository notificationLogRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final SagaCommandInbox commandInbox;
    private final NotificationDeliveryStateService deliveryStateService;

    @KafkaListener(
            topics = "saga-notification-command",
            containerFactory = "sagaKafkaListenerContainerFactory",
            groupId = "training-notification-saga"
    )
    @Transactional
    public void onCommand(SagaCommandEvent event) {
        log.info("Received saga-notification-command: sagaId={}, status={}",
                event.getSagaId(), event.getStatus());
        SagaCommandInbox.Claim claim = commandInbox.claim(event, STEP);
        if (claim.duplicate()) {
            persistResponse(event.getSagaId(), claim.responsePayload());
            return;
        }

        if ("ROLLBACK".equals(event.getStatus())) {
            handleRollback(event);
            return;
        }

        if (!"EXECUTE".equals(event.getStatus())) {
            return;
        }

        if (!claim.temporal()
                && notificationLogRepository.existsBySagaIdAndStep(event.getSagaId(), STEP)) {
            log.info("Notification for saga {} already processed, replying SUCCESS", event.getSagaId());
            publishResponse(event, "SUCCESS", null);
            return;
        }

        Map<String, Object> data = event.getData();
        String email = data != null ? String.valueOf(data.get("email")) : null;
        String username = data != null && data.get("username") != null
                ? String.valueOf(data.get("username")) : "пользователь";
        String userId = data != null ? String.valueOf(data.get("userId")) : null;

        if (email == null || email.isBlank() || "null".equals(email)
                || userId == null || "null".equals(userId)) {
            publishResponse(event, "FAILED",
                    Map.of("reason", "email or userId missing in payload"));
            return;
        }

        UUID userUuid;
        try {
            userUuid = UUID.fromString(userId);
        } catch (IllegalArgumentException e) {
            publishResponse(event, "FAILED", Map.of("reason", "userId is not a valid UUID"));
            return;
        }

        String operationId = event.getCommandId() != null ? event.getCommandId() : event.getEventId();
        if (operationId == null || operationId.isBlank()) {
            publishResponse(event, "FAILED", Map.of("reason", "stable notification operation ID is missing"));
            return;
        }

        NotificationRequest request = new NotificationRequest(
                email,
                "Добро пожаловать, " + username + "! Ваш аккаунт создан.",
                NotificationType.EMAIL
        );

        NotificationLog logEntry = new NotificationLog();
        logEntry.setCorrelationId(operationId);
        logEntry.setUserId(userUuid);
        logEntry.setEmail(email);
        logEntry.setType(NotificationType.EMAIL);
        logEntry.setStatus(NotificationLog.NotificationStatus.PENDING);
        logEntry.setMessage(request.message());
        logEntry.setSagaId(event.getSagaId());
        logEntry.setStep(STEP);
        try {
            deliveryStateService.reserve(logEntry);
        } catch (DataIntegrityViolationException e) {
            Optional<NotificationLog> existing =
                    deliveryStateService.findByCorrelationId(logEntry.getCorrelationId());
            if (existing.isEmpty()) {
                throw e;
            }
            publishExistingOutcome(event, existing.get());
            return;
        }

        boolean sent = emailNotificationService.sendSync(request);
        if (sent) {
            deliveryStateService.recordLegacyOutcome(
                    logEntry.getCorrelationId(), NotificationLog.NotificationStatus.SENT, null);
            publishResponse(event, "SUCCESS", null);
        } else {
            String reason = "SMTP outcome is unknown; automatic retry was not attempted";
            deliveryStateService.recordLegacyOutcome(
                    logEntry.getCorrelationId(), NotificationLog.NotificationStatus.UNKNOWN, reason);
            publishResponse(event, "FAILED", Map.of(
                    "deliveryStatus", NotificationLog.NotificationStatus.UNKNOWN.name(),
                    "reason", reason));
        }
    }

    private void publishExistingOutcome(SagaCommandEvent event, NotificationLog notification) {
        if (notification.getStatus() == NotificationLog.NotificationStatus.SENT) {
            publishResponse(event, "SUCCESS", null);
            return;
        }
        publishResponse(event, "FAILED", Map.of(
                "deliveryStatus", notification.getStatus() != null
                        ? notification.getStatus().name() : NotificationLog.NotificationStatus.UNKNOWN.name(),
                "reason", "An earlier delivery attempt exists; it was not sent again"));
    }

    private void handleRollback(SagaCommandEvent event) {
        publishResponse(event, "FAILED", Map.of(
                "reason", "Email delivery is an external side effect and cannot be reversed by saga compensation"),
                "NON_COMPENSATABLE");
    }

    private void publishResponse(SagaCommandEvent command, String status,
                                 Map<String, Object> extraData) {
        publishResponse(command, status, extraData,
                "FAILED".equals(status) ? "COMMAND_REJECTED" : null);
    }

    private void publishResponse(SagaCommandEvent command, String status,
                                 Map<String, Object> extraData, String errorCode) {
        try {
            Map<String, Object> data = extraData != null ? new HashMap<>(extraData) : null;

            SagaResponseEvent response = new SagaResponseEvent();
            response.setEventId(UUID.randomUUID().toString());
            response.setSagaId(command.getSagaId());
            response.setStep(STEP);
            response.setStatus(status);
            response.setData(data);
            response.setCommandId(command.getCommandId());
            response.setOperation(command.getOperation());
            response.setEventVersion(command.getEventVersion());
            response.setErrorCode(errorCode);

            String payload = objectMapper.writeValueAsString(response);
            persistResponse(command.getSagaId(), payload);
            if (command.getCommandId() != null) {
                commandInbox.complete(command.getCommandId(), payload);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to persist saga-notification-response", e);
        }
    }

    private void persistResponse(String sagaId, String payload) {
        OutboxEvent outboxEvent = new OutboxEvent();
        outboxEvent.setTopic("saga-notification-response");
        outboxEvent.setKey(sagaId);
        outboxEvent.setPayload(payload);
        outboxEventRepository.save(outboxEvent);
    }
}