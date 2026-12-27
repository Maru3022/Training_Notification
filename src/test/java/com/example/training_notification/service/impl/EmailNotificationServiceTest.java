package com.example.training_notification.service.impl;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationType;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class EmailNotificationServiceTest {

    private JavaMailSender mailSender;
    private SpringTemplateEngine templateEngine;
    private EmailNotificationService service;

    @BeforeEach
    void setUp() {
        mailSender = mock(JavaMailSender.class);
        templateEngine = mock(SpringTemplateEngine.class);
        service = new EmailNotificationService(mailSender, templateEngine);
        ReflectionTestUtils.setField(service, "senderEmail", "sender@example.test");
        when(mailSender.createMimeMessage())
                .thenAnswer(ignored -> new MimeMessage(Session.getInstance(new Properties())));
        when(templateEngine.process(eq("training-notification"), any(Context.class))).thenReturn("<html/>");
    }

    @Test
    void connectionRefusedIsRetryableBecauseSmtpWasNotReached() {
        doThrow(new MailSendException("SMTP connect failed", new ConnectException("Connection refused")))
                .when(mailSender).send(any(MimeMessage.class));

        EmailNotificationService.EmailDeliveryResult result = service.sendDetailed(request("user@example.test"));

        assertEquals(EmailNotificationService.EmailErrorKind.TEMPORARY, result.kind());
    }

    @Test
    void invalidRecipientIsPermanent() {
        doThrow(new MailSendException("SMTP rejected invalid recipient"))
                .when(mailSender).send(any(MimeMessage.class));

        EmailNotificationService.EmailDeliveryResult result = service.sendDetailed(request("not-an-address"));

        assertEquals(EmailNotificationService.EmailErrorKind.PERMANENT, result.kind());
        verify(mailSender).send(any(MimeMessage.class));
    }

    @Test
    void timeoutAfterSmtpSendStartedIsIndeterminateAndDoesNotExposeProviderDetails() {
        doThrow(new MailSendException("SMTP send timed out", new SocketTimeoutException("timed out")))
                .when(mailSender).send(any(MimeMessage.class));

        EmailNotificationService.EmailDeliveryResult result = service.sendDetailed(request("user@example.test"));

        assertEquals(EmailNotificationService.EmailErrorKind.INDETERMINATE, result.kind());
        assertEquals("MailSendException: mail delivery failed", result.reason());
        assertFalse(result.reason().contains("SMTP send timed out"));
    }

    private NotificationRequest request(String recipient) {
        return new NotificationRequest(recipient, "Hello", NotificationType.EMAIL);
    }
}
