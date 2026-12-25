package com.example.training_notification.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class NotificationCommandEvent {
    @JsonAlias({"eventId", "correlation_id"})
    private String correlationId;
    private String userId;
    private String email;
    @JsonAlias({"fullName", "username"})
    private String firstName;
}
