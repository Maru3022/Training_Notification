CREATE TABLE saga_command_inbox (
    command_id VARCHAR(255) PRIMARY KEY,
    request_hash CHAR(64) NOT NULL,
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('EXECUTE', 'COMPENSATE')),
    response_payload TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
