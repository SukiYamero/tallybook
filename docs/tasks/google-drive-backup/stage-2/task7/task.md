# Stage 2 / Task 7 — Sync schema, outbox triggers and `SyncStateStore`

Blocks: task8, task14, task15, task16, task17, task22. Blocked by: task1 (`SyncFileKind`, `SyncCheckpoint`).

## Goal

Durable sync bookkeeping per dataset and an outbox that no committed write can bypass.

## Files

- `Sync.sq` + `14.sqm` (→ schema 15) + generated `databases/15.db`:
  - `sync_state` (single row `id = 1`): `owner_subject`, `association` (`building` | `ready`),
    `association_counts`, `verified_base_file_id`, `last_known_bases` (IDs from the last successful
    listing), `missing_streak`, `staged_file_id`, `staged_kind`, `staged_sha256`, `staged_md5`,
    `staged_size`, `pause` (`none` | `update_required` | `choice_required` | `backups_missing` |
    `too_large` | `could_not_verify` | `check_date` | `drive_full`), `pause_detail`,
    `last_publish_at`, `compaction_phase` (`none` | `uploading` | `cleaning`), `base_size_alert` (0, 2
    or 4: the highest threshold already reported), `failure_reason` + `failure_streak`.
  - `sync_outbox(table_name, row_id, PRIMARY KEY (table_name, row_id))`.
  - `sync_staged(table_name, row_id, stamp)` — the keys captured into the staged file.
  - `sync_staged_plan(role, file_id)` — for a staged base: `manifest`, `supersedes` and `cleanup`
    rows, so a crash after the upload can still acknowledge it completely.
  - `sync_applied_file(file_id PRIMARY KEY, kind)`; `sync_base_manifest(base_id, file_id)`;
    `sync_cleanup(file_id PRIMARY KEY)`; `sync_quarantine(file_id PRIMARY KEY, reason)`.
  - For each stamped table (discovered in the test from the `updated_at` column, not from task1's
    list, plus `dataset_preference`): `AFTER INSERT` and `AFTER UPDATE ... WHEN NEW.updated_at IS NOT
    OLD.updated_at` triggers inserting `(table, NEW.id)` into `sync_outbox` with `OR IGNORE`
    (`dataset_preference` uses its fixed key). Seeded-name localization changes no stamp, so it
    enqueues nothing.
- `core/data/sync/SyncStateStore.kt` — the only code that writes the sync tables. Constructed from
  `(TallybookDatabase, dispatcher)` only, so association can use it on a privately opened database.
  Typed reads/observe, and transitions as plain functions meant to be called inside a caller's
  transaction (`TransactionWithoutReturn` receiver) plus suspend wrappers for standalone use:
  `create(owner, association)`, `markAssociationReady(counts)`, `stage(file, kind, digests, keys,
  plan)`, `acknowledgeStaged()` (deletes each staged key from the outbox only if the row still has the
  staged stamp, records the file and, for a base, its manifest as applied, sets the verified base,
  installs the plan's cleanup set, clears staged state and plan, sets `last_publish_at`),
  `clearStaged()`, `pause(reason, detail)`, `clearPause()`, `recordListing(baseIds)`,
  `missingObserved()`/`missingCleared()`, `removeCleanup(id)`, `setCompactionPhase`, `quarantine(id,
  reason)`, `raiseBaseSizeAlert(level)`, `recordFailure(reason)`/`clearFailure()`. Absent row reads as
  "no association".
- Tests (androidHostTest, file-backed): migration 14→15 on a populated database; every stamped table
  has both triggers; an insert, update, delete (tombstone), restore and tag-link-only change each
  enqueue the root; a no-op write and seed localization enqueue nothing; two interleaved transactions
  where the one that issued the lower stamp commits last both end up in the outbox; `acknowledgeStaged`
  keeps a key whose stamp changed after staging; a staged base's plan survives a reopen and is
  installed by `acknowledgeStaged`; each other transition.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
