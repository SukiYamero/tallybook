# Stage 2 / Task 1 — Snapshot rows, raw queries and coverage tests

Blocks: task2, task3, task5, task8. Blocked by: stage 1.

## Goal

A typed, complete, raw representation of every snapshot table, with tests that fail when a future
schema change forgets the snapshot.

## Context

- [README — Snapshot](../../README.md#snapshot). Snapshot tables (schema 14): `movimiento`,
  `movimiento_etiqueta`, `categoria`, `etiqueta`, `cuenta`, `transferencia`, `recurrencia`,
  `recurrencia_etiqueta`, `presupuesto`, `correccion_frase`, `dataset_preference`.
- `DatabaseSchemaTest` already builds fresh/migrated schemas and reads `sqlite_master`.

## Files

- `core/model/backup/SnapshotRows.kt`: one `@Serializable` row type per table mirroring every column
  exactly as stored (`@SerialName` = column name; text stamps; Long minor units; ISO civil dates as
  text; nullable columns nullable). `SnapshotTables` lists them with their table names.
- `core/model/backup/SnapshotFile.kt`: Drive-side descriptor `(fileId, datasetId, kind:
  Snapshot|Protected|Retired, parentFileId?, revision, sha256, size?, md5Checksum?, sha256Checksum?)`
  (`sha256` is our `appProperties` digest; the nullable fields are what Drive reports) — owned here,
  consumed by task5, task8, task9.
- Per `.sq` file: `selectAll<Table>Raw`, `insert<Table>Raw` (all columns, stamps preserved, never the
  repository paths that issue stamps or apply creation rules), `deleteAll<Table>`.
- Mappers row ↔ query result in `core/data/backup/SnapshotRowMappers.kt`.
- Tests (androidHostTest): tables in `sqlite_master` minus an allowlist (`backup_state`,
  `android_metadata`, `sqlite_sequence`) equal `SnapshotTables`; per table, `PRAGMA table_info` column
  names equal the serializer descriptor's element names; every table with an `updated_at` column
  appears in `selectMaxChangeStamp` (parse the query text or compare against a list asserted from
  `sqlite_master`); raw insert/select round-trip per table preserves stamps and nulls.

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
