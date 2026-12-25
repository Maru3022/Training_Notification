package com.example.training_notification.saga.outbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxClaimServiceTest {

    @Mock
    private OutboxEventRepository repository;

    @InjectMocks
    private OutboxClaimService service;

    @Test
    void markFailedSchedulesBoundedRetryAndClearsClaim() {
        OutboxEvent event = processingEvent(1, 5);
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(event));

        boolean updated = service.markFailed(1L, "claim-1", new IllegalStateException("broker unavailable"));

        assertThat(updated).isTrue();
        assertThat(event.getStatus()).isEqualTo(OutboxEvent.Status.RETRY_WAIT);
        assertThat(event.getNextRetryAt()).isAfter(LocalDateTime.now());
        assertThat(event.getClaimToken()).isNull();
        assertThat(event.getLockedUntil()).isNull();
        assertThat(event.getLastError()).contains("broker unavailable");
        verify(repository).save(event);
    }

    @Test
    void markFailedMovesEventToDeadAfterMaximumAttempts() {
        OutboxEvent event = processingEvent(5, 5);
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(event));

        boolean updated = service.markFailed(1L, "claim-1", new IllegalStateException("permanent broker error"));

        assertThat(updated).isTrue();
        assertThat(event.getStatus()).isEqualTo(OutboxEvent.Status.DEAD);
        assertThat(event.getNextRetryAt()).isNull();
        assertThat(event.getClaimToken()).isNull();
        verify(repository).save(event);
    }

    @Test
    void claimBatchReclaimsExpiredProcessingLeaseWithNewToken() {
        OutboxEvent expired = processingEvent(1, 5);
        expired.setLockedUntil(LocalDateTime.now().minusSeconds(1));
        when(repository.claimBatch(any(LocalDateTime.class), eq(1))).thenReturn(List.of(expired));
        when(repository.saveAll(anyList())).thenAnswer(call -> call.getArgument(0));

        var claimed = service.claimBatch(1);

        assertThat(claimed).hasSize(1);
        assertThat(expired.getStatus()).isEqualTo(OutboxEvent.Status.PROCESSING);
        assertThat(expired.getRetryCount()).isEqualTo(2);
        assertThat(expired.getClaimToken()).isNotBlank().isNotEqualTo("claim-1");
        assertThat(expired.getLockedUntil()).isAfter(LocalDateTime.now());
        verify(repository).markExpiredProcessingAsDead(any(LocalDateTime.class));
        verify(repository).claimBatch(any(LocalDateTime.class), eq(1));
        verify(repository).saveAll(anyList());
    }

    @Test
    void claimBatchRejectsNonPositiveBatchSize() {
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> service.claimBatch(0));
        verifyNoInteractions(repository);
    }

    @Test
    void staleClaimCannotChangeEventState() {
        OutboxEvent event = processingEvent(1, 5);
        event.setClaimToken("new-claim");
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(event));

        boolean updated = service.markSent(1L, "old-claim");

        assertThat(updated).isFalse();
        assertThat(event.getStatus()).isEqualTo(OutboxEvent.Status.PROCESSING);
        verify(repository, never()).save(event);
    }

    @Test
    void markSentClearsRetryAndLeaseMetadata() {
        OutboxEvent event = processingEvent(1, 5);
        event.setNextRetryAt(LocalDateTime.now().plusSeconds(30));
        event.setLastError("temporary error");
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(event));

        boolean updated = service.markSent(1L, "claim-1");

        assertThat(updated).isTrue();
        assertThat(event.getStatus()).isEqualTo(OutboxEvent.Status.SENT);
        assertThat(event.getProcessedAt()).isNotNull();
        assertThat(event.getNextRetryAt()).isNull();
        assertThat(event.getLastError()).isNull();
        assertThat(event.getClaimToken()).isNull();
        assertThat(event.getLockedUntil()).isNull();
        verify(repository).save(event);
    }

    private OutboxEvent processingEvent(int retryCount, int maxRetries) {
        OutboxEvent event = new OutboxEvent();
        event.setId(1L);
        event.setStatus(OutboxEvent.Status.PROCESSING);
        event.setRetryCount(retryCount);
        event.setMaxRetries(maxRetries);
        event.setClaimToken("claim-1");
        event.setLockedUntil(LocalDateTime.now().plusSeconds(60));
        return event;
    }
}