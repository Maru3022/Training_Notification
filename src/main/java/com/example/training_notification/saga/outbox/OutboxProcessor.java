package com.example.training_notification.saga.outbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class OutboxProcessor {

    private static final int BATCH_SIZE = 50;
    private static final long SEND_TIMEOUT_SECONDS = 20;

    private final OutboxClaimService outboxClaimService;
    private final KafkaTemplate<String, String> kafkaTemplate;

    @Scheduled(fixedDelay = 3000)
    public void processOutbox() {
        List<OutboxEvent> claimed = outboxClaimService.claimBatch(BATCH_SIZE);
        for (OutboxEvent event : claimed) {
            try {
                SendResult<String, String> result = kafkaTemplate
                        .send(event.getTopic(), event.getKey(), event.getPayload())
                        .get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (!outboxClaimService.markSent(event.getId(), event.getClaimToken())) {
                    log.warn("Outbox event {} was delivered by a stale lease; current claim was left unchanged",
                            event.getId());
                    continue;
                }
                log.debug("Outbox event {} delivered to {} partition {} offset {}",
                        event.getId(), event.getTopic(),
                        result.getRecordMetadata().partition(),
                        result.getRecordMetadata().offset());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                log.warn("Outbox publishing interrupted; event {} will be reclaimed after its lease expires",
                        event.getId());
                return;
            } catch (Exception failure) {
                boolean updated = outboxClaimService.markFailed(event.getId(), event.getClaimToken(), failure);
                if (updated) {
                    log.error("Outbox event {} failed; retry state persisted", event.getId(), failure);
                } else {
                    log.warn("Ignoring failure from stale Outbox lease for event {}", event.getId());
                }
            }
        }
    }
}