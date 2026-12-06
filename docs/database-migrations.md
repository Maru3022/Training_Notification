# Database schema management

The application uses Flyway migrations from `classpath:db/migration` and runs Hibernate with `ddl-auto=validate`. Flyway runs before Hibernate validates the entity mappings. Startup fails if a migration fails, an untracked non-empty database is found, or the migrated schema does not match the entities. Automatic baselining and Flyway clean are disabled.

## Clean database

For an empty PostgreSQL schema, normal application startup applies V1, V2, and V3 in order:

1. V1 creates `notification_logs`.
2. V2 creates `saga_command_inbox`.
3. V3 creates the remaining mapped tables (`users` and `outbox`), normalizes legacy-compatible `notification_logs` column widths, and ensures the Inbox operation constraint and timestamp default exist.

Subsequent startups validate Flyway history and do not reapply successful migrations. Do not use Hibernate `update` to create or alter application tables.

## Existing databases without Flyway history

Do not enable `spring.flyway.baseline-on-migrate`. Flyway must stop on a non-empty schema without history until an operator verifies it.

1. Stop application writers and take a verified backup. Inventory the schema read-only before baselining:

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

   Compare the result with V1/V2/V3 and the entity mappings below; also inspect Inbox `operation` and `request_hash` values.
2. Confirm that `notification_logs` has the V1 columns, UUID primary key, unique `correlation_id`, and notification correlation index. Before baselining, confirm all `email` values fit 512 characters and `type`/`status` values fit 50 characters. V3 refuses to narrow values that exceed those limits.
3. If there is no `saga_command_inbox`, baseline at version 1. If Hibernate already created the Inbox table, baseline at version 2 only after confirming its columns and types match `SagaCommandInboxEntry`. V3 adds the known missing operation check and `created_at` default for this Hibernate-created table.
4. Use a Flyway CLI version matching the Flyway libraries resolved by this application. Keep the database password in the operator's secret environment, not in command history:

   ```text
   flyway -url="$JDBC_URL" -user="$DB_USER" -schemas="$DB_SCHEMA" -defaultSchema="$DB_SCHEMA" -baselineVersion=1 -baselineDescription="verified legacy notification schema" baseline
   flyway -url="$JDBC_URL" -user="$DB_USER" -schemas="$DB_SCHEMA" -defaultSchema="$DB_SCHEMA" info
   ```

   Use `-baselineVersion=2` instead when the existing Inbox table has also been verified. After reviewing the baseline result, start the application normally; Flyway applies migrations above the baseline and Hibernate validates the result.
5. If any table, type, constraint, index, or data value cannot be verified, do not baseline. Preserve the database and arrange a separately reviewed, data-preserving schema repair. V3 uses `CREATE TABLE IF NOT EXISTS` only for tables that may already exist from Hibernate; Hibernate validation still rejects incompatible definitions.

Never run Flyway `clean` against a persistent database. Do not manually insert Flyway history rows or baseline an unverified schema. A schema already carrying Flyway history must be inspected with `info` and `validate`, not baselined again.

## Schema compatibility notes

The original entity defaults did not exactly match V1: JPA defaulted `email`, `type`, and `status` to `VARCHAR(255)` and `error_message` to `VARCHAR(2000)`, while V1 declares `VARCHAR(512)`, `VARCHAR(50)`, `VARCHAR(50)`, and `TEXT`. The entity mappings now declare the V1 definitions. V3 safely normalizes these columns for known Hibernate-created legacy schemas after checking values first.

V2 and `SagaCommandInboxEntry` agree on column names, PostgreSQL types, primary key, nullability, and lengths. V2 stores request hashes as `CHAR(64)`; V3 converts legacy Hibernate-created `VARCHAR(64)` hashes after verifying their length. Hibernate-created Inbox tables do not include V2's SQL check constraint or timestamp default; V3 installs these without recreating the table. `users` and `outbox` were also mapped entities without migration coverage, so V3 adds their schemas before Hibernate validation is enabled.

## Verification

The PostgreSQL Testcontainers lifecycle tests start the real Spring application against disposable schemas. They cover clean migration and Hibernate validation, restart/history stability, verified baselines at V1 and V2, reconciliation of an existing Hibernate-created Inbox, refusal to automatically baseline untracked schemas, and refusal to start with an incompatible schema. They do not connect to or migrate developer or production databases.
