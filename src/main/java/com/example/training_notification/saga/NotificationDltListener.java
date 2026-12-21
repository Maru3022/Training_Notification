package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Headers;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.messaging.MessageHeaders;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationDltListener {

    private final NotificationDeliveryStateService deliveryStateService;
    private final ObjectMapper objectMapper;

    @KafkaListener(
            topics = "${fitflow.notification.dlt-topic:saga.notification.send.DLT}",
            groupId = "training-notification-dlt",
            containerFactory = "notificationDltListenerContainerFactory")
    public void onDlt(byte[] payload, @Headers MessageHeaders headers, Acknowledgment acknowledgment) {
        if (payload == null) {
            log.error("Discarding null DLT tombstone");
            acknowledgment.acknowledge();
            return;
        }
        NotificationCommandEvent event;
        try {
            event = parseDltEvent(payload);
        } catch (java.io.IOException e) {
            log.error("Cannot parse DLT notification payload ({} bytes); original remains in DLT for diagnosis",
                    payload.length, e);
            acknowledgment.acknowledge();
            return;
        }
        if (event == null || event.getCorrelationId() == null || event.getCorrelationId().isBlank()) {
            log.error("Discarding DLT notification with missing correlationId; payloadBytes={}", payload.length);
            acknowledgment.acknowledge();
            return;
        }
        if (!isPersistable(event)) {
            log.error("Cannot persist DLT notification with out-of-range fields; original remains in DLT");
            acknowledgment.acknowledge();
            return;
        }
        deliveryStateService.recordDltFailure(event, dltFailureReason(headers));
        log.warn("Notification DLT outcome recorded correlationId={}", event.getCorrelationId());
        acknowledgment.acknowledge();
    }

    private NotificationCommandEvent parseDltEvent(byte[] payload) throws java.io.IOException {
        JsonNode root = objectMapper.readTree(payload);
        if (root != null && root.isTextual()) {
            root = objectMapper.readTree(root.asText());
        }
        if (root == null || !root.isObject()) {
            return null;
        }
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

    private String dltFailureReason(MessageHeaders headers) {
        Object value = headers.get(KafkaHeaders.DLT_EXCEPTION_MESSAGE);
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        String reason = value == null ? "Kafka listener failure reason unavailable" : value.toString();
        return reason.length() <= 1000 ? reason : reason.substring(0, 1000);
    }

    private boolean isPersistable(NotificationCommandEvent event) {
        String firstName = event.getFirstName() == null ? "user" : event.getFirstName();
        return event.getCorrelationId().length() <= 255
                && (event.getEmail() == null || event.getEmail().length() <= 512)
                && firstName.length() <= 992;
    }

    @KafkaListener(
            topics = "${fitflow.notification.replay-topic:saga.notification.send.REPLAY}",
            groupId = "training-notification-dlt-replay",
            containerFactory = "notificationKafkaListenerContainerFactory")
    public void replayFromDlt(NotificationCommandEvent event, Acknowledgment acknowledgment) {
        if (event == null || event.getCorrelationId() == null || event.getCorrelationId().isBlank()) {
            log.error("Rejecting DLT replay request with missing correlationId");
            acknowledgment.acknowledge();
            return;
        }
        boolean requeued = deliveryStateService.requeueFromDlt(event.getCorrelationId());
        if (requeued) {
            log.info("Queued DLT notification for controlled replay correlationId={}", event.getCorrelationId());
        } else {
            log.warn("Ignoring DLT replay for notification that is not in replayable DLT state correlationId={}",
                    event.getCorrelationId());
        }
        acknowledgment.acknowledge();
    }
}