# Stage 2 / Task 1 — Synced rows, aggregates, shared sync types and coverage tests

Blocks: task3, task4, task5, task7, task8, task10, task13, task15, task19. Blocked by: stage 1.

## Goal

A typed, complete, raw representation of every synced table, the model types every later task
shares, and tests that fail when a future schema change forgets sync.

## Context

- [README — Rows, aggregates and canonical form](../../README.md#rows-aggregates-and-canonical-form).
  Synced tables (schema 14 after stage 1): `movimiento`, `movimiento_etiqueta`, `categoria`,
  `etiqueta`, `cuenta`, `transferencia`, `recurrencia`, `recurrencia_etiqueta`, `presupuesto`,
  `correccion_frase`, `dataset_preference`.
- `DatabaseSchemaTest` already builds fresh/migrated schemas and reads `sqlite_master`.

## Files

- `core/model/sync/SyncRows.kt`: one `@Serializable` row type per table mirroring every column
  exactly as stored (`@SerialName` = column name; text stamps; Long minor units; ISO civil dates as
  text; nullable columns nullable). `SyncTables` lists them with their table names and marks roots and
  children.
- `core/model/sync/SyncAggregate.kt`: `AggregateKey(table, id)` (ordered by table, then id) and
  `SyncAggregate(key, root, children)` with `stamp` = the root's `updated_at`; children sorted by key.
- `core/model/sync/SyncTypes.kt` — the shared vocabulary, defined once here:
  - `SyncFileKind { Base, Change }` (the envelope `kind`, Drive's `tallybookKind` and `staged_kind`
    all use its lowercase name);
  - `Digests(sha256: String, md5: String, size: Long)`;
  - `CapturedContent(aggregates: List<SyncAggregate>, outboxKeys: Map<AggregateKey, ChangeStamp>)`;
  - `LocalHash(hash: String, outboxSize: Int)`;
  - `SyncStatus`: `UpToDate(lastBackupAt)`, `Pending`, `BackingUp`, `ConsentRequired`, `Offline`,
    `Failed(reason, retryable)`, `UpdateRequired`, `ChoiceRequired`, `BackupsMissing`, `TooLarge`,
    `CouldNotVerify`, `CheckDate`, `DriveFull` (not UI text);
  - `SyncCheckpoint` (named points such as `AfterStage`, `AfterCreate`, `AfterAcknowledge`,
    `AfterCleanupDelete`, `AssociationStep(n)`) and `fun interface SyncCheckpoints { suspend fun
    reached(point: SyncCheckpoint) }` with a no-op default: production code calls it at each
    persisted step so tests and debug tools can kill or delay there.
- Per `.sq` file: `selectAll<Table>RawOrdered` (`ORDER BY id`), `select<Table>RawByIds`,
  `upsert<Table>Raw` (all columns, stamps preserved; never the repository paths that issue stamps or
  apply creation rules), `delete<Child>Of(rootId)` + `insert<Child>Raw` for the two child tables,
  `deleteAll<Table>`.
- `core/data/sync/SyncRowMappers.kt`: row ↔ query result, and grouping children under roots.
- Tests (androidHostTest): tables in `sqlite_master` minus an allowlist (the sync tables of task7,
  `android_metadata`, `sqlite_sequence`) equal `SyncTables`; per table, `PRAGMA table_info` column
  names equal the serializer descriptor's element names; every table with an `updated_at` column
  appears in `selectMaxChangeStamp`; raw upsert/select round trip per table preserves stamps and
  nulls; upsert of an existing ID replaces it.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
