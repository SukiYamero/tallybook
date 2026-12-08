# Stage 2 / Task 3 — `DatasetSnapshotStore`

Blocks: task9, task12, stage 3. Blocked by: task1, task2.

## Goal

Capture a coherent committed dataset and replace a dataset's content atomically.

## Files

- `core/data/backup/DatasetSnapshotStore.kt` (dataset-scoped):
  ```kotlin
  suspend fun capture(owner: Dataset.Google, parentFileId: String?): DataOutcome<SnapshotEnvelope> // one read transaction
  suspend fun replaceWith(envelope: SnapshotEnvelope): DataOutcome<Unit> // one write transaction
  suspend fun revision(): DataOutcome<ChangeStamp?>
  ```
  `capture` reads every snapshot table and `selectMaxChangeStamp` inside one transaction (WAL; confirm
  the journal mode). `replaceWith` deletes every snapshot table and inserts all rows raw; any failure
  rolls back everything. It never touches `backup_state`. Callers prepare `ChangeClock` afterwards.
- Tests (androidHostTest, file-backed SQLDelight): capture → encode → decode → `replaceWith` into a
  fresh database equals the source table by table, including the primary currency; a forced failure in
  the middle of `replaceWith` leaves the destination byte-identical; a write committed during a
  capture is either fully in or fully out.

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
