package com.example.training_notification.repository;

import com.example.training_notification.entity.NotificationLog;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface NotificationLogRepository extends JpaRepository<NotificationLog, UUID> {
    boolean existsBySagaIdAndStep(String sagaId, String step);

    boolean existsByCorrelationId(String correlationId);

    Optional<NotificationLog> findByCorrelationId(String correlationId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT n FROM NotificationLog n WHERE n.correlationId = :correlationId")
    Optional<NotificationLog> findByCorrelationIdForUpdate(@Param("correlationId") String correlationId);

    @Query("""
            SELECT n FROM NotificationLog n
            WHERE (n.status = com.example.training_notification.entity.NotificationLog.NotificationStatus.PENDING
                   AND (n.nextAttemptAt IS NULL OR n.nextAttemptAt <= :cutoff))
            ORDER BY n.nextAttemptAt ASC NULLS FIRST, n.id ASC
            """)
    List<NotificationLog> findDuePending(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);

    @Query("""
            SELECT n FROM NotificationLog n
            WHERE n.status = com.example.training_notification.entity.NotificationLog.NotificationStatus.PROCESSING
              AND n.lastAttemptAt <= :cutoff
            ORDER BY n.lastAttemptAt ASC, n.id ASC
            """)
    List<NotificationLog> findStaleProcessing(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);
}