package com.example.training_notification.saga.outbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    @Query(value = """
            SELECT *
            FROM outbox
            WHERE retry_count < max_retries
              AND (
                    status = 'PENDING'
                    OR (status = 'RETRY_WAIT' AND (next_retry_at IS NULL OR next_retry_at <= :now))
                    OR (status = 'PROCESSING' AND (locked_until IS NULL OR locked_until <= :now))
                  )
            ORDER BY created_at ASC NULLS FIRST, id ASC
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> claimBatch(@Param("now") LocalDateTime now,
                                 @Param("batchSize") int batchSize);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OutboxEvent o WHERE o.id = :id")
    Optional<OutboxEvent> findByIdForUpdate(@Param("id") Long id);

    @Modifying
    @Query(value = """
            UPDATE outbox
            SET status = 'DEAD',
                locked_until = NULL,
                claim_token = NULL,
                next_retry_at = NULL,
                last_error = COALESCE(last_error, 'Processing lease expired after maximum attempts')
            WHERE status = 'PROCESSING'
              AND (locked_until IS NULL OR locked_until <= :now)
              AND retry_count >= max_retries
            """, nativeQuery = true)
    int markExpiredProcessingAsDead(@Param("now") LocalDateTime now);
}