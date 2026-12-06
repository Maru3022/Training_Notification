ALTER TABLE notification_logs
    ADD COLUMN IF NOT EXISTS attempt_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS last_attempt_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS error_kind VARCHAR(32);

CREATE INDEX IF NOT EXISTS idx_notification_delivery_recovery
    ON notification_logs(status, next_attempt_at);

CREATE INDEX IF NOT EXISTS idx_notification_processing_recovery
    ON notification_logs(status, last_attempt_at);
