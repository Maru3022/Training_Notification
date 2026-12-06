package com.example.training_notification.service.impl;

import com.example.training_notification.dto.NotificationRequest;
import com.example.training_notification.dto.NotificationType;
import com.example.training_notification.service.interfaces.NotificationSender;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.LocalDateTime;

@Service
@Slf4j
@RequiredArgsConstructor
public class EmailNotificationService implements NotificationSender {

    private final JavaMailSender mailSender;
    private final SpringTemplateEngine templateEngine;

    @Value("${spring.mail.username}")
    private String senderEmail;

    @Override
    @Async
    public void send(NotificationRequest request) {
        sendSync(request);
    }

    public boolean sendSync(NotificationRequest request) {
        return sendDetailed(request).delivered();
    }

    public EmailDeliveryResult sendDetailed(NotificationRequest request) {
        boolean sendStarted = false;
        try {
            log.debug("Sending email notification");

            MimeMessage mimeMessage = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, "UTF-8");

            helper.setFrom(senderEmail);
            helper.setTo(request.recipient());
            helper.setSubject("Workout notification");

            Context context = new Context();
            context.setVariable("trainingName", request.message());
            context.setVariable("trainingDate", request.trainingDate() != null ? request.trainingDate().toString() : LocalDateTime.now().toString());
            context.setVariable("trainingStatus", request.trainingStatus() != null ? request.trainingStatus() : "RECEIVED");

            String htmlContent = templateEngine.process("training-notification", context);
            helper.setText(htmlContent, true);
            sendStarted = true;
            mailSender.send(mimeMessage);

            log.info("Email notification sent");
            return EmailDeliveryResult.success();
        } catch (Exception e) {
            log.error("Email notification failed: {}", e.getClass().getSimpleName());
            return EmailDeliveryResult.failed(classify(e, sendStarted),
                    e.getClass().getSimpleName() + ": " + safeMessage(e));
        }
    }

    private EmailErrorKind classify(Exception e, boolean sendStarted) {
        if (hasPermanentFailure(e)) {
            return EmailErrorKind.PERMANENT;
        }
        if (sendStarted && hasDefinitelyPreSendConnectionFailure(e)) {
            return EmailErrorKind.TEMPORARY;
        }
        return sendStarted ? EmailErrorKind.INDETERMINATE : EmailErrorKind.PERMANENT;
    }

    private boolean hasPermanentFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            String message = cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (name.contains("address") || name.contains("invalidaddress")
                    || name.contains("mailauthentication") || message.contains("invalid recipient")
                    || message.contains("does not exist") || message.contains("user unknown")) {
                return true;
            }
        }
        return false;
    }

    private boolean hasDefinitelyPreSendConnectionFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            String message = cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (cause instanceof ConnectException || cause instanceof UnknownHostException
                    || name.contains("mailconnectexception") || message.contains("connection refused")
                    || message.contains("unknown host") || message.contains("could not connect")) {
                return true;
            }
        }
        return false;
    }

    private String safeMessage(Exception e) {
        String message = e.getMessage() == null ? "external mail delivery failed" : e.getMessage();
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }

    public enum EmailErrorKind { TEMPORARY, PERMANENT, INDETERMINATE }

    public record EmailDeliveryResult(boolean delivered, EmailErrorKind kind, String reason) {
        public static EmailDeliveryResult success() {
            return new EmailDeliveryResult(true, null, null);
        }
        public static EmailDeliveryResult failed(EmailErrorKind kind, String reason) {
            return new EmailDeliveryResult(false, kind, reason);
        }
    }

    @Override
    public boolean supports(NotificationType type) {
        return type == NotificationType.EMAIL;
    }
}
