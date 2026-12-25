# Database schema management

The application uses Flyway migrations from `classpath:db/migration` and runs Hibernate with `ddl-auto=validate`. Flyway runs before Hibernate validates the entity mappings. Startup fails if a migration fails, an untracked non-empty database is found, or the migrated schema does not match the entities. Automatic baselining and Flyway clean are disabled.

## Clean database

For an empty PostgreSQL schema, normal application startup applies V1 through V5 in order:

1. V1 creates `notification_logs`.
2. V2 creates `saga_command_inbox`.
3. V3 creates the remaining mapped tables (`users` and `outbox`), normalizes legacy-compatible `notification_logs` column widths, and ensures the Inbox operation constraint and timestamp default exist.
4. V4 independently verifies required keys, nullability, the actual operation-check expression, the notification correlation index, and required defaults/identity metadata.
5. V5 adds notification delivery attempt, retry scheduling, and error-diagnostic columns plus pending/stale recovery lookup indexes.

Subsequent startups validate Flyway history and do not reapply successful migrations. Do not use Hibernate `update` to create or alter application tables.

## Existing databases without Flyway history

Do not enable `spring.flyway.baseline-on-migrate`. Flyway must stop on a non-empty schema without history. A manual Flyway `baseline` command by itself is not safe: use the production `LegacySchemaBaseline` command below, which validates the schema before it writes Flyway history.

1. Stop application writers and take a verified backup. Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, and `SPRING_FLYWAY_SCHEMAS` in the operator's protected environment. The schema variable must identify exactly one schema. The command accepts only baseline version `1` or `2`; credentials are never passed as command-line arguments.

   From the application repository, run the validator and baseline operation together:

   ```text
   mvn -q compile -Dexec.mainClass=com.example.training_notification.database.LegacySchemaBaseline -Dexec.args=1 org.codehaus.mojo:exec-maven-plugin:3.5.0:java
   ```

   Use `-Dexec.args=2` only when the legacy Inbox already exists and passes validation. A rejected schema leaves Flyway history untouched and receives no automatic repair. Do not follow a rejection by running the Flyway CLI `baseline` command manually.

2. The command validates against the current schema and allows only these states:

   - **V1:** `notification_logs` is present and matches the supported legacy entity/V1 columns and constraints; `saga_command_inbox` is absent.
   - **V2:** the same valid `notification_logs` plus an Inbox with the exact mapped columns and supported types. The Inbox operation check may be absent (known Hibernate-created form) or must have the expected PostgreSQL-normalized expression and be validated. Its `created_at` default may be absent or `CURRENT_TIMESTAMP`.
   - `users` and `outbox` may both be absent or both be present and structurally valid. A partial pair is rejected.

   Both states require `notification_logs` primary key and unique `correlation_id`, and a valid, non-partial, single-column B-tree index on `correlation_id`. Names are not used to establish index or check semantics. Required types, lengths, nullability, defaults, and identity generation are inspected using PostgreSQL catalog metadata. Extra tables/columns and unsupported constraints are rejected.

3. The validator rejects fixed-width `CHAR` for notification string columns, unsupported column types, missing constraints/indexes, incomplete `users`/`outbox`, incorrect check expressions, invalid hash/operation values, and notification values that V3 would otherwise need to narrow. It emits only schema-level diagnostics, never row values.

4. After the baseline command succeeds, inspect Flyway history and start the application normally. V2 and V3/V4 execute in order and Hibernate `validate` remains enabled. If validation fails, preserve the database and arrange a separately reviewed, data-preserving repair.

The read-only inventory queries below are useful for diagnosis, but are not a substitute for the validator:

   ```sql
   SELECT table_name, column_name, data_type, udt_name, character_maximum_length,
          is_nullable, column_default
   FROM information_schema.columns
   WHERE table_schema = current_schema()
     AND table_name IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
   ORDER BY table_name, ordinal_position;

   SELECT table_name, constraint_name, constraint_type
   FROM information_schema.table_constraints
   WHERE table_schema = current_schema()
     AND table_name IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
   ORDER BY table_name, constraint_name;

   SELECT tablename, indexname, indexdef
   FROM pg_indexes
   WHERE schemaname = current_schema()
     AND tablename IN ('notification_logs', 'saga_command_inbox', 'users', 'outbox')
   ORDER BY tablename, indexname;
   ```

Never run Flyway `clean` against a persistent database. Do not manually insert Flyway history rows or baseline an unverified schema. A schema already carrying Flyway history must be inspected with `info` and `validate`, not baselined again.

## Schema compatibility notes

The original entity defaults did not exactly match V1: JPA defaulted `email`, `type`, and `status` to `VARCHAR(255)` and `error_message` to `VARCHAR(2000)`, while V1 declares `VARCHAR(512)`, `VARCHAR(50)`, `VARCHAR(50)`, and `TEXT`. The entity mappings now declare the V1 definitions. V3 safely normalizes these columns for known Hibernate-created legacy schemas after checking values first.

V2 and `SagaCommandInboxEntry` agree on column names, PostgreSQL types, primary key, nullability, and lengths. V2 stores request hashes as `CHAR(64)`; the known Hibernate-created legacy form is `VARCHAR(64)`. Before converting `VARCHAR` to `CHAR`, both the baseline validator and V3 require a canonical 64-character lowercase hexadecimal hash. This excludes trailing spaces or any other value that could be changed by PostgreSQL's fixed-width `CHAR` semantics. A pre-existing `CHAR(64)` value is not converted. V3 refuses fixed-width `CHAR` in notification string columns because casting `CHAR` to `VARCHAR` strips trailing spaces. No values are trimmed or normalized. Hibernate-created Inbox tables may omit the V2 operation check and timestamp default; V3 adds these only after checking any existing check expression and all stored operation values. `users` and `outbox` were also mapped entities without migration coverage, so V3 adds their schemas before Hibernate validation is enabled.

## Verification

The PostgreSQL Testcontainers lifecycle tests invoke the same `LegacySchemaBaseline` production code used by the operator command, then start the real Spring application so Flyway applies pending migrations and Hibernate validates the result. They cover valid V1/V2 baselines, repeated startup, missing keys/indexes, a wrong check expression, partial mapped tables, unsupported types, fixed-width strings, a trailing-space hash, and no data/schema changes on baseline rejection. Tests run only against disposable PostgreSQL containers.
