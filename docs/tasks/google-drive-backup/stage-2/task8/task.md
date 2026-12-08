# Stage 2 / Task 8 — `SyncLocalStore`: capture, local hash, restamp, replace

Blocks: task14, task16, task17, task22. Blocked by: task1, task3, task7.

## Goal

Read coherent sets of local aggregates for publication and verification, and prepare a dataset's
rows for sync, composing `SyncStateStore` inside its transactions.

## Files

- `core/data/sync/SyncLocalStore.kt`, constructed from `(TallybookDatabase, SyncStateStore,
  dispatcher, node)` only (usable on a privately opened database). Every method is one transaction:
  ```kotlin
  suspend fun captureBase(): DataOutcome<CapturedContent>     // every non-SEED aggregate, ordered + outbox keys/stamps
  suspend fun captureChanges(): DataOutcome<CapturedContent?> // outbox keys with this node's stamp; null if none
  suspend fun localHash(): DataOutcome<LocalHash>             // canonical hash + outbox size
  suspend fun restampForSync(clock: ChangeClock): DataOutcome<Int> // every non-system SEED row gets a real stamp
  suspend fun mergeIn(aggregates: Sequence<SyncAggregate>): DataOutcome<Unit> // SyncMerge into this database
  suspend fun replaceWith(aggregates: Sequence<SyncAggregate>): DataOutcome<Unit>
  ```
  - `captureChanges` deletes from the outbox every key whose row carries another node's stamp or
    `SEED` (a merged row, a seed write), so the outbox can empty.
  - `restampForSync` gives every row stamped `SEED` that is not a system categoría (default cash
    cuentas, `dataset_preference`, migration-6 user rows) a fresh stamp, one per row, in one
    transaction ([README](../../README.md#rows-aggregates-and-canonical-form)).
  - `mergeIn` applies `SyncMerge.merge` against the current rows (root upsert, child set replaced);
    used by association to move guest rows into an existing Google dataset; the triggers enqueue what
    it writes.
  - `replaceWith` deletes every synced table and upserts all rows raw, clearing the outbox; any
    failure rolls back everything.
  - Callers prepare `ChangeClock` after `mergeIn`/`replaceWith`. Confirm WAL journal mode in a test.
- Tests (androidHostTest, file-backed): a key overwritten by another node's stamp and a SEED write
  are dropped by `captureChanges`; `localHash` equals `CanonicalContent.hash` of a full capture; a
  write committed during a capture is either fully in or fully out; `restampForSync` leaves system
  categorías alone and stamps the rest above the stored maximum; `mergeIn` keeps the newer of two
  rows and enqueues only what changed; a forced failure in `replaceWith` leaves the destination
  unchanged.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
