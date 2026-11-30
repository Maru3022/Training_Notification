package com.example.training_notification.service.impl;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

@Service
@Slf4j
public class TelegramMessageSender {

    @Value("${telegram.bot.token}")
    private String botToken;

    private final RestTemplate restTemplate = new RestTemplate();

    @CircuitBreaker(name = "telegram", fallbackMethod = "sendFallback")
    @Retry(name = "telegram")
    public void send(String target, String text) {
        String url = UriComponentsBuilder
                .fromUriString("https://api.telegram.org/bot" + botToken + "/sendMessage")
                .queryParam("chat_id", target)
                .queryParam("text", text)
                .build()
                .toUriString();

        org.springframework.http.ResponseEntity<String> response =
                restTemplate.getForEntity(url, String.class);
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new org.springframework.web.client.HttpClientErrorException(response.getStatusCode());
        }
        log.info("[SUCCESS] Telegram notification sent to: {}", target);
    }

    public void sendFallback(String target, String text, Exception e) {
        log.error("[FALLBACK] Telegram notification failed for {}: {}", target, e.getMessage());
    }
}