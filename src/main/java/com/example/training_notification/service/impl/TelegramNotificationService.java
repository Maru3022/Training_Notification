package com.example.training_notification.service.impl;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.service.interfaces.NotificationSender;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

@Service
@Slf4j
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true", matchIfMissing = false)
public class TelegramNotificationService implements NotificationSender {

    @Value("${telegram.bot.token}")
    private String botToken;

    private final RestTemplate restTemplate = new RestTemplate();

    @Override
    public void send(NotificationRequest request) {
        sendTelegramMessage(request.recipient(), request.message());
    }

    @CircuitBreaker(name = "telegram", fallbackMethod = "sendFallback")
    @Retry(name = "telegram")
    public void sendTelegramMessage(String target, String text) {
        String url = UriComponentsBuilder
                .fromUriString("https://api.telegram.org/bot" + botToken + "/sendMessage")
                .queryParam("chat_id", target)
                .queryParam("text", text)
                .build()
                .toUriString();

        try {
            restTemplate.getForObject(url, String.class);
            log.info("[SUCCESS] Telegram notification sent to: {}", target);
        } catch (Exception e) {
            log.error("[ERROR] Failed to send Telegram notification to {}: {}", target, e.getMessage());
            throw e;
        }
    }

    public void sendFallback(String target, String text, Exception e) {
        log.error("[FALLBACK] Telegram notification failed for {}: {}", target, e.getMessage());
    }

    @Override
    public boolean supports(NotificationType type) {
        return type == NotificationType.TELEGRAM;
    }
}