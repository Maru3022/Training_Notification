package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.messaging.MessageHeaders;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class NotificationDltListenerTest {

    @Test
    void dltRecordIsRecordedAndAcknowledged() throws Exception {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        NotificationCommandEvent event = new NotificationCommandEvent(
                "correlation-dlt", "user-1", "user@example.test", "User");
        byte[] payload = new ObjectMapper().writeValueAsBytes(event);

        new NotificationDltListener(state, new ObjectMapper()).onDlt(payload, new MessageHeaders(Map.of()), ack);

        verify(state).recordDltFailure(event, "Kafka listener failure reason unavailable");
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

        new NotificationDltListener(state, new ObjectMapper()).onDlt(
                "{invalid".getBytes(java.nio.charset.StandardCharsets.UTF_8), new MessageHeaders(Map.of()), ack);

        verify(state, never()).recordDltFailure(any(), any());
        verify(ack).acknowledge();
    }

    @Test
    void replayRequestUsesOnlyCorrelationIdAndAcknowledges() {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        when(state.requeueFromDlt("correlation-dlt")).thenReturn(true);

        new NotificationDltListener(state, new ObjectMapper()).replayFromDlt(
                new NotificationCommandEvent("correlation-dlt", null, null, null), ack);

        verify(state).requeueFromDlt("correlation-dlt");
        verify(ack).acknowledge();
    }

    @Test
    void dltDatabaseFailureIsSurfacedForRetry() {
        NotificationDeliveryStateService state = mock(NotificationDeliveryStateService.class);
        Acknowledgment ack = mock(Acknowledgment.class);
        doThrow(new IllegalStateException("database unavailable")).when(state).recordDltFailure(any(), any());

        assertThrows(IllegalStateException.class, () -> new NotificationDltListener(state, new ObjectMapper())
                .onDlt("{\"correlationId\":\"c-1\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        new MessageHeaders(Map.of()), ack));

        verify(ack, never()).acknowledge();
    }
}
