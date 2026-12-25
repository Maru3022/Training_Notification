package com.example.training_notification.saga;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Repository
public class SagaCommandInbox {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public SagaCommandInbox(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public Claim claim(SagaCommandEvent command, String expectedStep) {
        if (command.getCommandId() == null && command.getOperation() == null
                && command.getEventVersion() == null) {
            return Claim.legacy();
        }
        validate(command, expectedStep);
        String requestHash = requestHash(command);
        int inserted = jdbcTemplate.update("""
                INSERT INTO saga_command_inbox
                    (command_id, request_hash, operation, response_payload)
                VALUES (?, ?, ?, NULL)
                ON CONFLICT (command_id) DO NOTHING
                """, command.getCommandId(), requestHash, command.getOperation());
        if (inserted == 1) {
            return Claim.owner();
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT request_hash, response_payload FROM saga_command_inbox WHERE command_id = ?",
                command.getCommandId());
        if (rows.size() != 1 || !requestHash.equals(rows.get(0).get("request_hash"))) {
            throw new IllegalStateException("Temporal commandId was reused with a different payload");
        }
        Object storedResponse = rows.get(0).get("response_payload");
        if (!(storedResponse instanceof String response) || response.isBlank()) {
            throw new IllegalStateException("Committed Temporal command has no stored outcome");
        }
        return Claim.duplicate(response);
    }

    public String findResponse(String commandId) {
        List<String> rows = jdbcTemplate.query(
                "SELECT response_payload FROM saga_command_inbox WHERE command_id = ?",
                (resultSet, rowNum) -> resultSet.getString(1),
                commandId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void complete(String commandId, String responsePayload) {
        int updated = jdbcTemplate.update(
                "UPDATE saga_command_inbox SET response_payload = ? WHERE command_id = ?",
                responsePayload, commandId);
        if (updated != 1) {
            throw new IllegalStateException("Temporal command inbox row disappeared before completion");
        }
    }

    private void validate(SagaCommandEvent command, String expectedStep) {
        if (command.getCommandId() == null || command.getCommandId().isBlank()
                || command.getEventId() == null || command.getEventId().isBlank()
                || command.getSagaId() == null || command.getSagaId().isBlank()
                || !expectedStep.equals(command.getStep())
                || !Integer.valueOf(1).equals(command.getEventVersion())) {
            throw new IllegalArgumentException("Invalid Temporal command envelope");
        }
        String expectedOperation = "EXECUTE".equals(command.getStatus())
                ? "EXECUTE"
                : "ROLLBACK".equals(command.getStatus()) ? "COMPENSATE" : null;
        if (expectedOperation == null || !expectedOperation.equals(command.getOperation())) {
            throw new IllegalArgumentException("Temporal command operation does not match status");
        }
        String expectedId = command.getSagaId() + ":" + expectedStep + ":"
                + ("COMPENSATE".equals(expectedOperation) ? "ROLLBACK" : "EXECUTE");
        if (!expectedId.equals(command.getCommandId())) {
            throw new IllegalArgumentException("Temporal commandId does not match saga, step and operation");
        }
    }

    private String requestHash(SagaCommandEvent command) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("sagaId", command.getSagaId());
        canonical.put("step", command.getStep());
        canonical.put("status", command.getStatus());
        canonical.put("operation", command.getOperation());
        canonical.put("eventVersion", command.getEventVersion());
        canonical.put("data", command.getData());
        try {
            byte[] bytes = objectMapper.copy()
                    .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                    .writeValueAsBytes(canonical);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not fingerprint Temporal command", e);
        }
    }

    public record Claim(boolean temporal, boolean duplicate, String responsePayload) {
        private static Claim legacy() { return new Claim(false, false, null); }
        private static Claim owner() { return new Claim(true, false, null); }
        private static Claim duplicate(String payload) { return new Claim(true, true, payload); }
    }
}
