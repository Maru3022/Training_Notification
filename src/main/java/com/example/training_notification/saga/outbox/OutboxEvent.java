package com.example.training_notification.saga.outbox;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "outbox")
@Getter
@Setter
public class OutboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String topic;

    @Column(name = "event_key")
    private String key;

    @Column(columnDefinition = "TEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    private Status status;

    @Column(name = "retry_count", nullable = false)
    private Integer retryCount = 0;

    @Column(name = "max_retries", nullable = false)
    private Integer maxRetries = 5;

    private LocalDateTime nextRetryAt;

    @Column(columnDefinition = "TEXT")
    private String lastError;

    private LocalDateTime lockedUntil;

    @Column(length = 36)
    private String claimToken;

    private LocalDateTime createdAt;
    private LocalDateTime processedAt;

    public enum Status { PENDING, PROCESSING, RETRY_WAIT, SENT, DEAD }

    @PrePersist
    public void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (status == null) status = Status.PENDING;
        if (retryCount == null) retryCount = 0;
        if (maxRetries == null || maxRetries < 1) maxRetries = 5;
    }
}