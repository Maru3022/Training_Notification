package com.example.training_notification.saga.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OutboxProcessorTest {

    @Test
    void successfulPublishMarksEventSentAndClearsRetryMetadata() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        OutboxEvent event = event(2, 5);
        event.setErrorMessage("previous temporary failure");
        when(repository.findDuePending(eq(OutboxEvent.Status.PENDING), any(), any()))
                .thenReturn(List.of(event));
        when(kafka.send("saga.notification.response", "key-1", "payload"))
                .thenReturn(CompletableFuture.completedFuture(null));

        new OutboxProcessor(repository, kafka).processOutbox();

        assertEquals(OutboxEvent.Status.SENT, event.getStatus());
        assertNull(event.getNextAttemptAt());
        assertNull(event.getErrorMessage());
        assertNotNull(event.getProcessedAt());
        verify(repository).save(event);
    }

    @Test
    void transientKafkaFailureSchedulesBoundedRetry() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        OutboxEvent event = event(0, 5);
        when(repository.findDuePending(eq(OutboxEvent.Status.PENDING), any(), any()))
                .thenReturn(List.of(event));
        when(kafka.send(eq("saga.notification.response"), eq("key-1"), eq("payload")))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));

        new OutboxProcessor(repository, kafka).processOutbox();

        assertEquals(1, event.getRetryCount());
        assertEquals(OutboxEvent.Status.PENDING, event.getStatus());
        assertNotNull(event.getNextAttemptAt());
        assertTrue(event.getNextAttemptAt().isAfter(LocalDateTime.now()));
        verify(repository).save(event);
        verify(kafka, never()).send(any(ProducerRecord.class));
    }

    @Test
    void exhaustedRetriesPublishToDltAndMarkEventDeadLetter() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        OutboxEvent event = event(5, 5);
        when(repository.findDuePending(eq(OutboxEvent.Status.PENDING), any(), any()))
                .thenReturn(List.of(event));
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        new OutboxProcessor(repository, kafka).processOutbox();

        assertEquals(OutboxEvent.Status.DEAD_LETTER, event.getStatus());
        assertNotNull(event.getProcessedAt());
        assertNull(event.getNextAttemptAt());
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka).send(captor.capture());
        ProducerRecord<String, String> deadLetter = captor.getValue();
        assertEquals("training.notification.outbox.DLT", deadLetter.topic());
        assertNotNull(deadLetter.headers().lastHeader("outbox-event-id"));
        assertNotNull(deadLetter.headers().lastHeader("original-topic"));
        verify(repository).save(event);
    }

    @Test
    void failedDltPublishRemainsPendingForRecovery() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        OutboxEvent event = event(5, 5);
        when(repository.findDuePending(eq(OutboxEvent.Status.PENDING), any(), any()))
                .thenReturn(List.of(event));
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("dlt unavailable")));

        new OutboxProcessor(repository, kafka).processOutbox();

        assertEquals(OutboxEvent.Status.PENDING, event.getStatus());
        assertTrue(event.getErrorMessage().startsWith("DLT publish failed:"));
        assertTrue(event.getNextAttemptAt().isAfter(LocalDateTime.now()));
        verify(repository).save(event);
    }

    private OutboxEvent event(int retries, int maxRetries) {
        OutboxEvent event = new OutboxEvent();
        event.setId(42L);
        event.setTopic("saga.notification.response");
        event.setKey("key-1");
        event.setPayload("payload");
        event.setStatus(OutboxEvent.Status.PENDING);
        event.setRetryCount(retries);
        event.setMaxRetries(maxRetries);
        event.setErrorMessage("broker unavailable");
        return event;
    }
}
