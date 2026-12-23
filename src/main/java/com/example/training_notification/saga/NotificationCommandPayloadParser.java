package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.StringJoiner;

@Component
@RequiredArgsConstructor
public class NotificationCommandPayloadParser {

    private static final String[] CORRELATION_FIELDS = {
            "correlationId", "correlation_id", "correlationID",
            "eventId", "event_id", "eventID"
    };
    private static final String[] USER_ID_FIELDS = {"userId", "user_id"};
    private static final String[] EMAIL_FIELDS = {"email", "emailAddress", "email_address"};
    private static final String[] NAME_FIELDS = {
            "firstName", "first_name", "fullName", "full_name", "username"
    };
    private static final String[] ENVELOPE_FIELDS = {"event", "payload", "data"};

    private final ObjectMapper objectMapper;

    public NotificationCommandEvent parse(byte[] payload) {
        if (payload == null) {
            throw new IllegalArgumentException("Notification Kafka payload is null");
        }
        return parse(new String(payload, StandardCharsets.UTF_8));
    }

    public NotificationCommandEvent parse(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Notification Kafka payload is empty");
        }

        JsonNode root = readTree(payload);
        int unwrapCount = 0;
        while (root != null && root.isTextual() && unwrapCount < 2) {
            root = readTree(root.textValue());
            unwrapCount++;
        }

        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Notification Kafka payload must contain a JSON object");
        }

        JsonNode event = findEventNode(root, 0);
        String correlationId = firstText(event, CORRELATION_FIELDS);
        if (correlationId == null) {
            throw new IllegalArgumentException(
                    "Notification event is missing correlationId/eventId; fields=" + fieldNames(event));
        }

        return new NotificationCommandEvent(
                correlationId,
                firstText(event, USER_ID_FIELDS),
                firstText(event, EMAIL_FIELDS),
                firstText(event, NAME_FIELDS));
    }

    private JsonNode readTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Notification Kafka payload is not valid JSON", e);
        }
    }

    private JsonNode findEventNode(JsonNode node, int depth) {
        if (node == null || !node.isObject() || depth >= 3) {
            return node;
        }
        if (firstText(node, CORRELATION_FIELDS) != null) {
            return node;
        }
        for (String envelopeField : ENVELOPE_FIELDS) {
            JsonNode nested = node.get(envelopeField);
            if (nested != null && nested.isObject()) {
                JsonNode candidate = findEventNode(nested, depth + 1);
                if (firstText(candidate, CORRELATION_FIELDS) != null) {
                    return candidate;
                }
            }
        }
        return node;
    }

    private String firstText(JsonNode node, String[] fieldNames) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (String fieldName : fieldNames) {
            JsonNode value = node.get(fieldName);
            if (value == null || value.isNull() || !value.isValueNode()) {
                continue;
            }
            String text = value.asText();
            if (!text.isBlank()) {
                return text.trim();
            }
        }
        return null;
    }

    private String fieldNames(JsonNode node) {
        if (node == null || !node.isObject()) {
            return "[]";
        }
        StringJoiner fields = new StringJoiner(", ", "[", "]");
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            fields.add(names.next());
        }
        return fields.toString();
    }
}
