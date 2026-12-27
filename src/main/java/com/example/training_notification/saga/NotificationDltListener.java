package com.example.training_notification.saga;

import com.example.training_notification.dto.NotificationCommandEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationDltListener {

    private final NotificationDeliveryStateService deliveryStateService;
    private final NotificationCommandPayloadParser payloadParser;

    @KafkaListener(
            topics = "${fitflow.notification.dlt-topic:saga.notification.send.DLT}",
            groupId = "training-notification-dlt",
            containerFactory = "notificationDltListenerContainerFactory")
    public void onDlt(byte[] payload, Acknowledgment acknowledgment) {
        NotificationCommandEvent event;
        try {
            event = payloadParser.parse(payload);
        } catch (IllegalArgumentException e) {
            log.error("Discarding unparseable DLT notification ({} bytes): {}",
                    payload == null ? 0 : payload.length, e.getMessage());
            acknowledgment.acknowledge();
            return;
        }
        if (!isPersistable(event)) {
            log.error("Cannot persist DLT notification with out-of-range fields; original remains in DLT for diagnosis");
            acknowledgment.acknowledge();
            return;
        }
        deliveryStateService.recordDltFailure(event,
                "Kafka listener processing failed; inspect restricted DLT record for diagnostics");
        log.warn("Notification DLT outcome recorded correlationId={}",
                event.getCorrelationId());
        acknowledgment.acknowledge();
    }

    private boolean isPersistable(NotificationCommandEvent event) {
        String firstName = event.getFirstName() == null ? "user" : event.getFirstName();
        return event.getCorrelationId().length() <= 255
                && (event.getEmail() == null || event.getEmail().length() <= 512)
                && firstName.length() <= 992;
    }

    @KafkaListener(
            topics = "${fitflow.notification.replay-topic:saga.notification.send.REPLAY}",
            groupId = "training-notification-dlt-replay",
            containerFactory = "notificationKafkaListenerContainerFactory")
    public void replayFromDlt(String payload, Acknowledgment acknowledgment) {
        NotificationCommandEvent event = payloadParser.parse(payload);
        boolean requeued = deliveryStateService.requeueFromDlt(event.getCorrelationId());
        if (requeued) {
            log.info("Queued DLT notification for controlled replay correlationId={}", event.getCorrelationId());
        } else {
            log.warn("Ignoring DLT replay for notification that is not in replayable DLT state correlationId={}",
                    event.getCorrelationId());
        }
        acknowledgment.acknowledge();
    }
}
