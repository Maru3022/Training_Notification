package com.example.training_notification.service.impl;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.service.interfaces.NotificationSender;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.net.URI;

@Service
@Slf4j
@ConditionalOnProperty(name = "telegram.enabled", havingValue = "true", matchIfMissing = false)
public class TelegramNotificationService implements NotificationSender {

    private final String botToken;
    private final RestTemplate restTemplate;

    public TelegramNotificationService(@Value("${telegram.bot.token}") String botToken) {
        if (botToken == null || botToken.isBlank()) {
            throw new IllegalStateException(
                    "Telegram notifications are enabled but TELEGRAM_BOT_TOKEN is not configured");
        }
        this.botToken = botToken;
        this.restTemplate = new RestTemplate();
    }

    @Override
    public void send(NotificationRequest request) {
        sendTelegramMessage(request.recipient(), request.message());
    }

    public void sendTelegramMessage(String target, String message) {
        if (target == null || target.isBlank()) {
            log.warn("Telegram notification skipped because the recipient is missing");
            return;
        }

        URI endpoint = URI.create("https://api.telegram.org/bot" + botToken + "/sendMessage");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("chat_id", target);
        form.add("text", message == null ? "" : message);

        try {
            restTemplate.postForObject(endpoint, new HttpEntity<>(form, headers), String.class);
            log.info("Telegram notification sent");
        } catch (Exception e) {
            // HTTP client exceptions may contain the request URI, including the bot token.
            log.error("Telegram notification failed: {}", e.getClass().getSimpleName());
        }
    }

    @Override
    public boolean supports(NotificationType type) {
        return type == NotificationType.TELEGRAM;
    }
}
