package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class NotificationDltListenerTest {

    @Test
    void dltRecordIsRecordedAndAcknowledgedWhenJsonSerializerWrappedTheOriginalValue() throws Exception {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        ObjectMapper objectMapper = new ObjectMapper();
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-dlt", "user-1", "user@example.test", "User");
        String originalJson = objectMapper.writeValueAsString(event);
        byte[] jsonSerializerPayload = objectMapper.writeValueAsBytes(originalJson);
        NotificationCommandPayloadParser parser = new NotificationCommandPayloadParser(objectMapper);

        new NotificationDltListener(state, parser).onDlt(jsonSerializerPayload, ack);

        verify(state).recordDltFailure(event,
                "Kafka listener processing failed; inspect restricted DLT record for diagnostics");
        verify(ack).acknowledge();
    }

    @Test
    void legacyUserCreatedPayloadMapsEventIdToCorrelationId() throws Exception {
        NotificationCommandEvent event = new ObjectMapper().readValue("""
                {
                  "eventId": "legacy-correlation",
                  "userId": "user-1",
                  "email": "user@example.test",
                  "username": "legacy-user",
                  "fullName": "Legacy User",
                  "occurredAt": 1797847086,
                  "success": true
                }
                """, NotificationCommandEvent.class);

        org.junit.jupiter.api.Assertions.assertEquals("legacy-correlation", event.getCorrelationId());
        org.junit.jupiter.api.Assertions.assertEquals("user-1", event.getUserId());
        org.junit.jupiter.api.Assertions.assertEquals("user@example.test", event.getEmail());
        org.junit.jupiter.api.Assertions.assertEquals("Legacy User", event.getFirstName());
    }

    @Test
    void malformedDltRecordIsAcknowledgedWithoutRecursiveDltPublishing() {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        NotificationCommandPayloadParser parser =
                new NotificationCommandPayloadParser(new ObjectMapper());

        new NotificationDltListener(state, parser).onDlt(
                "{invalid".getBytes(java.nio.charset.StandardCharsets.UTF_8), ack);

        verify(state, never()).recordDltFailure(any(), any());
        verify(ack).acknowledge();
    }

    @Test
    void replayRequestUsesOnlyCorrelationIdAndAcknowledges() throws Exception {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        when(state.requeueFromDlt("correlation-dlt")).thenReturn(true);
        NotificationCommandPayloadParser parser =
                new NotificationCommandPayloadParser(new ObjectMapper());

        new NotificationDltListener(state, parser).replayFromDlt(
                "{\"correlationId\":\"correlation-dlt\"}", ack);

        verify(state).requeueFromDlt("correlation-dlt");
        verify(ack).acknowledge();
    }

    @Test
    void dltDatabaseFailureIsSurfacedForRetry() {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        doThrow(new IllegalStateException("database unavailable")).when(state).recordDltFailure(any(), any());
        NotificationCommandPayloadParser parser =
                new NotificationCommandPayloadParser(new ObjectMapper());

        assertThrows(IllegalStateException.class, () -> new NotificationDltListener(state, parser)
                .onDlt("{\"correlationId\":\"c-1\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8), ack));

        verify(ack, never()).acknowledge();
    }
}
