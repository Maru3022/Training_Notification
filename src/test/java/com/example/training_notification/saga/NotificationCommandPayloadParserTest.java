package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotificationCommandPayloadParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final NotificationCommandPayloadParser parser =
            new NotificationCommandPayloadParser(objectMapper);

    @Test
    void parsesTrainingServiceUserCreatedEvent() {
        String payload = """
                {
                  "eventId": "training-event-1",
                  "userId": "6d4d7d9d-bdc8-4911-8e34-2d4ed17b6d68",
                  "username": "fitflow-user",
                  "email": "user@example.test",
                  "fullName": "FitFlow User",
                  "occurredAt": 1798041056000
                }
                """;

        NotificationCommandEvent event = parser.parse(payload);

        assertEquals("training-event-1", event.getCorrelationId());
        assertEquals("6d4d7d9d-bdc8-4911-8e34-2d4ed17b6d68", event.getUserId());
        assertEquals("user@example.test", event.getEmail());
        assertEquals("FitFlow User", event.getFirstName());
    }

    @Test
    void parsesSagaOrchestratorUserCreatedEvent() {
        String payload = """
                {
                  "correlationId": "saga-correlation-1",
                  "userId": "6d4d7d9d-bdc8-4911-8e34-2d4ed17b6d68",
                  "username": "fitflow-user",
                  "email": "user@example.test",
                  "fullName": "FitFlow User",
                  "success": false,
                  "errorMessage": null
                }
                """;

        NotificationCommandEvent event = parser.parse(payload);

        assertEquals("saga-correlation-1", event.getCorrelationId());
        assertEquals("user@example.test", event.getEmail());
        assertEquals("FitFlow User", event.getFirstName());
    }

    @Test
    void parsesSnakeCaseAndNestedEventEnvelope() {
        String payload = """
                {
                  "data": {
                    "correlation_id": "snake-correlation-1",
                    "user_id": "6d4d7d9d-bdc8-4911-8e34-2d4ed17b6d68",
                    "email_address": "user@example.test",
                    "first_name": "FitFlow"
                  },
                  "metadata": {
                    "source": "integration-test"
                  }
                }
                """;

        NotificationCommandEvent event = parser.parse(payload);

        assertEquals("snake-correlation-1", event.getCorrelationId());
        assertEquals("6d4d7d9d-bdc8-4911-8e34-2d4ed17b6d68", event.getUserId());
        assertEquals("user@example.test", event.getEmail());
        assertEquals("FitFlow", event.getFirstName());
    }

    @Test
    void unwrapsJsonStringWrittenToDeadLetterTopic() throws Exception {
        String original = """
                {
                  "correlationId": "dlt-correlation-1",
                  "userId": "6d4d7d9d-bdc8-4911-8e34-2d4ed17b6d68",
                  "email": "user@example.test",
                  "username": "FitFlow"
                }
                """;
        String jsonSerializerPayload = objectMapper.writeValueAsString(original);

        NotificationCommandEvent event = parser.parse(
                jsonSerializerPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertEquals("dlt-correlation-1", event.getCorrelationId());
        assertEquals("user@example.test", event.getEmail());
        assertEquals("FitFlow", event.getFirstName());
    }

    @Test
    void missingCorrelationIdFailsWithFieldNamesButNoPayloadValues() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> parser.parse("{\"userId\":\"private-user\",\"email\":\"private@example.test\"}"));

        assertTrue(error.getMessage().contains("userId"));
        assertTrue(error.getMessage().contains("email"));
        assertFalse(error.getMessage().contains("private-user"));
        assertFalse(error.getMessage().contains("private@example.test"));
    }
}
