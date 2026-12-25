CREATE TEMP TABLE fitflow_expected_inbox_check (
    operation VARCHAR(16) NOT NULL,
    CONSTRAINT fitflow_expected_operation_check
        CHECK (operation IN ('EXECUTE', 'COMPENSATE'))
) ON COMMIT DROP;

DO $$
DECLARE
    expected_constraint_definition TEXT;
    actual_constraint_definition TEXT;
    check_constraint_count INTEGER;
    missing_key_constraints INTEGER;
    missing_not_null_columns INTEGER;
    correlation_index_count INTEGER;
    created_at_default TEXT;
    outbox_identity TEXT;
BEGIN
    SELECT pg_get_constraintdef(oid)
    INTO expected_constraint_definition
    FROM pg_constraint
    WHERE conrelid = 'pg_temp.fitflow_expected_inbox_check'::regclass
      AND conname = 'fitflow_expected_operation_check';

    SELECT COUNT(*), MIN(pg_get_constraintdef(oid))
    INTO check_constraint_count, actual_constraint_definition
    FROM pg_constraint
    WHERE conrelid = 'saga_command_inbox'::regclass
      AND contype = 'c';

    IF check_constraint_count <> 1
       OR actual_constraint_definition IS DISTINCT FROM expected_constraint_definition THEN
        RAISE EXCEPTION 'saga_command_inbox operation CHECK is missing or has an unsupported definition';
    END IF;

    WITH required_constraints(table_name, constraint_type, column_name) AS (
        VALUES
            ('notification_logs', 'p', 'id'),
            ('notification_logs', 'u', 'correlation_id'),
            ('saga_command_inbox', 'p', 'command_id'),
            ('users', 'p', 'id'),
            ('outbox', 'p', 'id')
    )
    SELECT COUNT(*)
    INTO missing_key_constraints
    FROM required_constraints required
    WHERE NOT EXISTS (
        SELECT 1
        FROM pg_class table_row
        JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
        JOIN pg_attribute column_row
          ON column_row.attrelid = table_row.oid
         AND column_row.attname = required.column_name
         AND NOT column_row.attisdropped
        JOIN pg_constraint constraint_row
          ON constraint_row.conrelid = table_row.oid
         AND constraint_row.contype::TEXT = required.constraint_type
         AND constraint_row.conkey = ARRAY[column_row.attnum]::SMALLINT[]
         AND constraint_row.convalidated
        WHERE schema_row.nspname = current_schema()
          AND table_row.relname = required.table_name
          AND table_row.relkind IN ('r', 'p')
    );

    IF missing_key_constraints <> 0 THEN
        RAISE EXCEPTION 'legacy schema is missing required primary/unique key constraints';
    END IF;

    WITH required_not_null_columns(table_name, column_name) AS (
        VALUES
            ('saga_command_inbox', 'request_hash'),
            ('saga_command_inbox', 'operation'),
            ('saga_command_inbox', 'created_at'),
            ('users', 'email')
    )
    SELECT COUNT(*)
    INTO missing_not_null_columns
    FROM required_not_null_columns required
    WHERE NOT EXISTS (
        SELECT 1
        FROM information_schema.columns column_row
        WHERE column_row.table_schema = current_schema()
          AND column_row.table_name = required.table_name
          AND column_row.column_name = required.column_name
          AND column_row.is_nullable = 'NO'
    );

    IF missing_not_null_columns <> 0 THEN
        RAISE EXCEPTION 'legacy schema is missing required NOT NULL column constraints';
    END IF;

    SELECT COUNT(*)
    INTO correlation_index_count
    FROM pg_index index_row
    JOIN pg_class table_row ON table_row.oid = index_row.indrelid
    JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
    JOIN pg_class index_name ON index_name.oid = index_row.indexrelid
    JOIN pg_attribute column_row
      ON column_row.attrelid = table_row.oid
     AND column_row.attname = 'correlation_id'
     AND NOT column_row.attisdropped
    JOIN pg_am access_method ON access_method.oid = index_name.relam
    WHERE schema_row.nspname = current_schema()
      AND table_row.relname = 'notification_logs'
      AND index_row.indisvalid
      AND index_row.indisready
      AND NOT index_row.indisunique
      AND index_row.indnatts = 1
      AND index_row.indnkeyatts = 1
      AND index_row.indkey[0] = column_row.attnum
      AND index_row.indpred IS NULL
      AND index_row.indexprs IS NULL
      AND access_method.amname = 'btree';

    IF correlation_index_count <> 1 THEN
        RAISE EXCEPTION 'notification_logs correlation index is missing or malformed';
    END IF;

    SELECT column_default
    INTO created_at_default
    FROM information_schema.columns
    WHERE table_schema = current_schema()
      AND table_name = 'saga_command_inbox'
      AND column_name = 'created_at'
      AND is_nullable = 'NO';

    IF created_at_default IS DISTINCT FROM 'CURRENT_TIMESTAMP' THEN
        RAISE EXCEPTION 'saga_command_inbox.created_at must be NOT NULL with CURRENT_TIMESTAMP default';
    END IF;

    SELECT is_identity || ':' || identity_generation
    INTO outbox_identity
    FROM information_schema.columns
    WHERE table_schema = current_schema()
      AND table_name = 'outbox'
      AND column_name = 'id';

    IF outbox_identity IS DISTINCT FROM 'YES:BY DEFAULT' THEN
        RAISE EXCEPTION 'outbox.id must be a BY DEFAULT identity column';
    END IF;
END;
$$;
