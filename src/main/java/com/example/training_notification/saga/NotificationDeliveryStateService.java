package com.example.training_notification.saga;

import com.example.training_notification.entity.NotificationLog;
import com.example.training_notification.repository.NotificationLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class NotificationDeliveryStateService {

    private final NotificationLogRepository notificationLogRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserve(NotificationLog notification) {
        notificationLogRepository.saveAndFlush(notification);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<NotificationLog> findByCorrelationId(String correlationId) {
        return notificationLogRepository.findByCorrelationId(correlationId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordOutcome(String correlationId, NotificationLog.NotificationStatus outcome,
                              String errorMessage) {
        NotificationLog notification = notificationLogRepository.findByCorrelationId(correlationId)
                .orElseThrow(() -> new IllegalStateException(
                        "Notification delivery reservation disappeared before recording its outcome"));
        if (notification.getStatus() != NotificationLog.NotificationStatus.PENDING) {
            if (notification.getStatus() == outcome) {
                return;
            }
            throw new IllegalStateException("Notification delivery outcome is already final");
        }

        notification.setStatus(outcome);
        notification.setErrorMessage(errorMessage);
        if (outcome == NotificationLog.NotificationStatus.SENT) {
            notification.setSentAt(LocalDateTime.now());
        }
        notificationLogRepository.save(notification);
    }
}
