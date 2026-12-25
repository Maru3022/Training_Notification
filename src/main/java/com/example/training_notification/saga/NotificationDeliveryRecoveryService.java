package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import com.example.training_notification.service.impl.EmailNotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationDeliveryRecoveryService {

    private static final int BATCH_SIZE = 100;

    private final NotificationLogRepository notificationLogRepository;
    private final EmailNotificationService emailNotificationService;
    private final NotificationDeliveryStateService deliveryStateService;

    @Value("${fitflow.notification.processing-timeout-ms:300000}")
    private long processingTimeoutMs = 300_000L;

    @Scheduled(fixedDelayString = "${fitflow.notification.recovery-delay-ms:30000}")
    public void recoverPendingDeliveries() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime staleBefore = now.minus(Duration.ofMillis(processingTimeoutMs));
        List<NotificationLog> stale =
                notificationLogRepository.findStaleProcessing(staleBefore, PageRequest.of(0, BATCH_SIZE));
        for (NotificationLog delivery : stale) {
            deliveryStateService.markStaleProcessingUnknown(delivery.getCorrelationId(), staleBefore);
        }

        List<NotificationLog> due =
                notificationLogRepository.findDuePending(now, PageRequest.of(0, BATCH_SIZE));
        for (NotificationLog candidate : due) {
            Optional<NotificationLog> claimed =
                    deliveryStateService.startAttempt(candidate.getCorrelationId(), now);
            claimed.ifPresent(this::sendClaimedDelivery);
        }
    }

    private void sendClaimedDelivery(NotificationLog delivery) {
        EmailNotificationService.EmailDeliveryResult result;
        if (delivery.getEmail() == null || delivery.getEmail().isBlank()) {
            result = EmailNotificationService.EmailDeliveryResult.failed(
                    EmailNotificationService.EmailErrorKind.PERMANENT, "Missing recipient email");
        } else {
            NotificationType type = delivery.getType() == null ? NotificationType.EMAIL : delivery.getType();
            result = emailNotificationService.sendDetailed(
                    new NotificationRequest(delivery.getEmail(), delivery.getMessage(), type));
        }
        deliveryStateService.recordOutcome(delivery.getCorrelationId(), result);
    }
}
