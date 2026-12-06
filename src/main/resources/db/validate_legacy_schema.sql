DO $$
DECLARE
    requested_version INTEGER;
    has_users BOOLEAN;
    has_outbox BOOLEAN;
    has_inbox BOOLEAN;
    unexpected_tables TEXT;
    expected_constraint_definition TEXT;
    actual_constraint_definition TEXT;
    check_constraint_count INTEGER;
    check_constraint_valid BOOLEAN;
    missing_columns INTEGER;
    extra_columns INTEGER;
    missing_constraints INTEGER;
    correlation_index_count INTEGER;
BEGIN
    requested_version := current_setting('fitflow.baseline_version')::INTEGER;
    IF requested_version NOT IN (1, 2) THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: baseline version must be 1 or 2';
    END IF;

    IF to_regclass(format('%I.%I', current_schema(), 'flyway_schema_history')) IS NOT NULL THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: Flyway history already exists';
    END IF;

    IF to_regclass(format('%I.%I', current_schema(), 'notification_logs')) IS NULL THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: notification_logs is missing';
    END IF;

    has_users := to_regclass(format('%I.%I', current_schema(), 'users')) IS NOT NULL;
    has_outbox := to_regclass(format('%I.%I', current_schema(), 'outbox')) IS NOT NULL;
    has_inbox := to_regclass(format('%I.%I', current_schema(), 'saga_command_inbox')) IS NOT NULL;

    IF has_users IS DISTINCT FROM has_outbox THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: users and outbox must either both exist or both be absent';
    END IF;
    IF (requested_version = 1 AND has_inbox)
       OR (requested_version = 2 AND NOT has_inbox) THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: Inbox presence does not match the requested baseline version';
    END IF;

    SELECT string_agg(table_name, ', ' ORDER BY table_name)
    INTO unexpected_tables
    FROM information_schema.tables
    WHERE table_schema = current_schema()
      AND table_name NOT IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox');
    IF unexpected_tables IS NOT NULL THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: schema contains unsupported tables';
    END IF;

    CREATE TEMP TABLE fitflow_expected_columns (
        table_name TEXT NOT NULL,
        column_name TEXT NOT NULL,
        allowed_types TEXT[] NOT NULL,
        allowed_lengths INTEGER[],
        nullable BOOLEAN NOT NULL,
        PRIMARY KEY (table_name, column_name)
    ) ON COMMIT DROP;

    INSERT INTO fitflow_expected_columns VALUES
        ('notification_logs', 'id', ARRAY['uuid'], NULL, FALSE),
        ('notification_logs', 'correlation_id', ARRAY['varchar'], ARRAY[255], TRUE),
        ('notification_logs', 'user_id', ARRAY['uuid'], NULL, TRUE),
        ('notification_logs', 'email', ARRAY['varchar'], ARRAY[255, 512], TRUE),
        ('notification_logs', 'type', ARRAY['varchar'], ARRAY[50, 255], TRUE),
        ('notification_logs', 'status', ARRAY['varchar'], ARRAY[50, 255], TRUE),
        ('notification_logs', 'sent_at', ARRAY['timestamp'], NULL, TRUE),
        ('notification_logs', 'error_message', ARRAY['varchar', 'text'], ARRAY[2000], TRUE),
        ('notification_logs', 'message', ARRAY['varchar'], ARRAY[1000], TRUE),
        ('notification_logs', 'saga_id', ARRAY['varchar'], ARRAY[255], TRUE),
        ('notification_logs', 'step', ARRAY['varchar'], ARRAY[255], TRUE);

    IF has_users THEN
        INSERT INTO fitflow_expected_columns VALUES
            ('users', 'id', ARRAY['uuid'], NULL, FALSE),
            ('users', 'email', ARRAY['varchar'], ARRAY[255], FALSE),
            ('users', 'username', ARRAY['varchar'], ARRAY[255], TRUE),
            ('users', 'full_name', ARRAY['varchar'], ARRAY[255], TRUE);

        INSERT INTO fitflow_expected_columns VALUES
            ('outbox', 'id', ARRAY['int8'], NULL, FALSE),
            ('outbox', 'topic', ARRAY['varchar'], ARRAY[255], TRUE),
            ('outbox', 'event_key', ARRAY['varchar'], ARRAY[255], TRUE),
            ('outbox', 'payload', ARRAY['text'], NULL, TRUE),
            ('outbox', 'status', ARRAY['varchar'], ARRAY[255], TRUE),
            ('outbox', 'created_at', ARRAY['timestamp'], NULL, TRUE),
            ('outbox', 'processed_at', ARRAY['timestamp'], NULL, TRUE);
    END IF;

    IF has_inbox THEN
        INSERT INTO fitflow_expected_columns VALUES
            ('saga_command_inbox', 'command_id', ARRAY['varchar'], ARRAY[255], FALSE),
            ('saga_command_inbox', 'request_hash', ARRAY['varchar', 'bpchar'], ARRAY[64], FALSE),
            ('saga_command_inbox', 'operation', ARRAY['varchar'], ARRAY[16], FALSE),
            ('saga_command_inbox', 'response_payload', ARRAY['text'], NULL, TRUE),
            ('saga_command_inbox', 'created_at', ARRAY['timestamptz'], NULL, FALSE);
    END IF;

    SELECT COUNT(*)
    INTO missing_columns
    FROM fitflow_expected_columns expected
    LEFT JOIN information_schema.columns actual
      ON actual.table_schema = current_schema()
     AND actual.table_name = expected.table_name
     AND actual.column_name = expected.column_name
    WHERE actual.column_name IS NULL
       OR actual.udt_name <> ALL(expected.allowed_types)
       OR (expected.allowed_lengths IS NOT NULL
           AND actual.character_maximum_length IS NOT NULL
           AND actual.character_maximum_length <> ALL(expected.allowed_lengths))
       OR (expected.allowed_lengths IS NOT NULL
           AND actual.character_maximum_length IS NULL
           AND actual.udt_name = ANY(expected.allowed_types)
           AND actual.udt_name NOT IN ('text', 'uuid', 'timestamp', 'timestamptz', 'int8'))
       OR (expected.nullable AND actual.is_nullable <> 'YES')
       OR (NOT expected.nullable AND actual.is_nullable <> 'NO');

    IF missing_columns <> 0 THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: required columns have incompatible types or nullability';
    END IF;

    SELECT COUNT(*)
    INTO extra_columns
    FROM information_schema.columns actual
    WHERE actual.table_schema = current_schema()
      AND actual.table_name IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
      AND NOT EXISTS (
          SELECT 1
          FROM fitflow_expected_columns expected
          WHERE expected.table_name = actual.table_name
            AND expected.column_name = actual.column_name
      );

    IF extra_columns <> 0 THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: existing tables contain unsupported columns';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
          AND column_default IS NOT NULL
          AND NOT (table_name = 'saga_command_inbox'
                   AND column_name = 'created_at'
                   AND column_default = 'CURRENT_TIMESTAMP')
    ) THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: a column has an unsupported database default';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM notification_logs
        WHERE length(email) > 512
           OR length(type) > 50
           OR length(status) > 50
    ) THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: notification values exceed the supported V1 column lengths';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = 'notification_logs'
          AND column_name IN ('email', 'type', 'status', 'error_message')
          AND data_type = 'character'
    ) THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: fixed-width CHAR notification columns are unsupported';
    END IF;

    IF has_inbox THEN
        IF EXISTS (
            SELECT 1
            FROM information_schema.columns
            WHERE table_schema = current_schema()
              AND table_name = 'saga_command_inbox'
              AND column_name = 'created_at'
              AND column_default IS NOT NULL
              AND column_default <> 'CURRENT_TIMESTAMP'
        ) THEN
            RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: Inbox created_at has an unsupported default';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM saga_command_inbox
            WHERE request_hash !~ '^[0-9a-f]{64}$'
        ) THEN
            RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: Inbox contains a request hash that is not 64 lowercase hexadecimal characters';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM saga_command_inbox
            WHERE operation NOT IN ('EXECUTE', 'COMPENSATE')
        ) THEN
            RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: Inbox contains an unsupported operation value';
        END IF;

        CREATE TEMP TABLE fitflow_expected_inbox_check (
            operation VARCHAR(16) NOT NULL,
            CONSTRAINT fitflow_expected_operation_check
                CHECK (operation IN ('EXECUTE', 'COMPENSATE'))
        ) ON COMMIT DROP;

        SELECT pg_get_constraintdef(oid)
        INTO expected_constraint_definition
        FROM pg_constraint
        WHERE conrelid = 'pg_temp.fitflow_expected_inbox_check'::regclass
          AND conname = 'fitflow_expected_operation_check';

        SELECT COUNT(*), MIN(pg_get_constraintdef(oid)), bool_and(convalidated)
        INTO check_constraint_count, actual_constraint_definition, check_constraint_valid
        FROM pg_constraint
        WHERE conrelid = format('%I.%I', current_schema(), 'saga_command_inbox')::regclass
          AND contype = 'c';

        IF check_constraint_count > 1
           OR (check_constraint_count = 1
               AND (actual_constraint_definition IS DISTINCT FROM expected_constraint_definition
                    OR NOT check_constraint_valid)) THEN
            RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: Inbox operation CHECK has an unsupported definition';
        END IF;
    END IF;

    IF has_users THEN
        IF EXISTS (
            SELECT 1
            FROM information_schema.columns
            WHERE table_schema = current_schema()
              AND table_name = 'outbox'
              AND column_name = 'id'
              AND (is_identity <> 'YES' OR identity_generation <> 'BY DEFAULT')
        ) THEN
            RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: outbox.id is not a BY DEFAULT identity column';
        END IF;
    END IF;

    CREATE TEMP TABLE fitflow_expected_key (
        table_name TEXT NOT NULL,
        constraint_type "char" NOT NULL,
        column_name TEXT NOT NULL,
        PRIMARY KEY (table_name, constraint_type, column_name)
    ) ON COMMIT DROP;

    INSERT INTO fitflow_expected_key VALUES
        ('notification_logs', 'p', 'id'),
        ('notification_logs', 'u', 'correlation_id');
    IF has_users THEN
        INSERT INTO fitflow_expected_key VALUES ('users', 'p', 'id'), ('outbox', 'p', 'id');
    END IF;
    IF has_inbox THEN
        INSERT INTO fitflow_expected_key VALUES ('saga_command_inbox', 'p', 'command_id');
    END IF;

    SELECT COUNT(*)
    INTO missing_constraints
    FROM fitflow_expected_key expected
    WHERE NOT EXISTS (
        SELECT 1
        FROM pg_class table_row
        JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
        JOIN pg_attribute column_row
          ON column_row.attrelid = table_row.oid
         AND column_row.attname = expected.column_name
         AND NOT column_row.attisdropped
        JOIN pg_constraint constraint_row
          ON constraint_row.conrelid = table_row.oid
         AND constraint_row.contype = expected.constraint_type
         AND constraint_row.conkey = ARRAY[column_row.attnum]::smallint[]
         AND constraint_row.convalidated
        WHERE schema_row.nspname = current_schema()
          AND table_row.relname = expected.table_name
    );

    IF missing_constraints <> 0 THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: required primary key or unique constraint is missing';
    END IF;

    IF EXISTS (
        SELECT 1
        FROM information_schema.tables table_row
        JOIN LATERAL (
            SELECT COUNT(*) AS actual_count
            FROM pg_constraint constraint_row
            WHERE constraint_row.conrelid =
                format('%I.%I', current_schema(), table_row.table_name)::regclass
              AND constraint_row.contype IN ('p', 'u', 'f', 'c')
        ) counts ON TRUE
        WHERE table_row.table_schema = current_schema()
          AND table_row.table_name IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
          AND counts.actual_count <> (
              SELECT COUNT(*)
              FROM fitflow_expected_key expected
              WHERE expected.table_name = table_row.table_name
          ) + CASE WHEN table_row.table_name = 'saga_command_inbox'
                    AND check_constraint_count = 1 THEN 1 ELSE 0 END
    ) THEN
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: tables contain unsupported constraints';
    END IF;

    SELECT COUNT(*)
    INTO correlation_index_count
    FROM pg_index index_row
    JOIN pg_class table_row ON table_row.oid = index_row.indrelid
    JOIN pg_namespace schema_row ON schema_row.oid = table_row.relnamespace
    JOIN pg_attribute column_row
      ON column_row.attrelid = table_row.oid
     AND column_row.attname = 'correlation_id'
     AND NOT column_row.attisdropped
    JOIN pg_class index_name ON index_name.oid = index_row.indexrelid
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
        RAISE EXCEPTION USING MESSAGE = 'LEGACY_SCHEMA: notification correlation index is missing or malformed';
    END IF;
END;
$$;
