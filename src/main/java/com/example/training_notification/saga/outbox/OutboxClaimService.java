package com.example.training_notification.saga.outbox;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class OutboxClaimService {

    private static final long LEASE_SECONDS = 120;
    private static final long MAX_BACKOFF_SECONDS = 300;
    private static final int MAX_ERROR_LENGTH = 4000;

    private final OutboxEventRepository outboxEventRepository;

    @Transactional
    public List<OutboxEvent> claimBatch(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive");
        }

        LocalDateTime now = LocalDateTime.now();
        outboxEventRepository.markExpiredProcessingAsDead(now);
        List<OutboxEvent> claimed = outboxEventRepository.claimBatch(now, batchSize);
        for (OutboxEvent event : claimed) {
            event.setStatus(OutboxEvent.Status.PROCESSING);
            event.setRetryCount(event.getRetryCount() + 1);
            event.setClaimToken(UUID.randomUUID().toString());
            event.setLockedUntil(now.plusSeconds(LEASE_SECONDS));
        }
        return outboxEventRepository.saveAll(claimed);
    }

    @Transactional
    public boolean markSent(Long eventId, String claimToken) {
        OutboxEvent event = findOwnedClaim(eventId, claimToken);
        if (event == null) {
            return false;
        }
        event.setStatus(OutboxEvent.Status.SENT);
        event.setProcessedAt(LocalDateTime.now());
        event.setNextRetryAt(null);
        event.setLockedUntil(null);
        event.setClaimToken(null);
        event.setLastError(null);
        outboxEventRepository.save(event);
        return true;
    }

    @Transactional
    public boolean markFailed(Long eventId, String claimToken, Exception failure) {
        OutboxEvent event = findOwnedClaim(eventId, claimToken);
        if (event == null) {
            return false;
        }

        LocalDateTime now = LocalDateTime.now();
        String message = failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage());
        event.setLastError(message.substring(0, Math.min(message.length(), MAX_ERROR_LENGTH)));
        event.setLockedUntil(null);
        event.setClaimToken(null);

        if (event.getRetryCount() >= event.getMaxRetries()) {
            event.setStatus(OutboxEvent.Status.DEAD);
            event.setNextRetryAt(null);
        } else {
            event.setStatus(OutboxEvent.Status.RETRY_WAIT);
            int exponent = Math.min(Math.max(event.getRetryCount(), 1), 8);
            long delaySeconds = Math.min(MAX_BACKOFF_SECONDS, 1L << exponent);
            event.setNextRetryAt(now.plusSeconds(delaySeconds));
        }

        outboxEventRepository.save(event);
        return true;
    }

    private OutboxEvent findOwnedClaim(Long eventId, String claimToken) {
        OutboxEvent event = outboxEventRepository.findByIdForUpdate(eventId)
                .orElseThrow(() -> new IllegalStateException("Claimed outbox event disappeared: " + eventId));
        if (event.getStatus() != OutboxEvent.Status.PROCESSING
                || claimToken == null
                || !claimToken.equals(event.getClaimToken())) {
            return null;
        }
        return event;
    }
}