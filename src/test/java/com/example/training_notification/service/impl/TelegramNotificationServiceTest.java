package com.example.training_notification.service.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TelegramNotificationServiceTest {
    @Test
    void refusesToStartWhenTelegramIsEnabledWithoutABotToken() {
        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new TelegramNotificationService(" "));

        assertEquals(
                "Telegram notifications are enabled but TELEGRAM_BOT_TOKEN is not configured",
                exception.getMessage());
    }
}
