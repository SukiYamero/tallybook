# Stage 2 / Task 8 — Backup state and head analysis

Blocks: task9, task10. Blocked by: stage 1 (uses `SnapshotFile` from task1; if task1 has not
landed, depend on task1 too).

## Goal

The durable bookkeeping of one Google dataset's backups, and the pure decision of whether this device
may publish given a Drive listing. Both are fully testable without HTTP.

## Files

- `BackupState.sq` + `14.sqm` (→ schema 15) + generated `databases/15.db`: single row
  (`id = 1`): `owner_subject`, `baseline` (`unknown` | `empty` | `acknowledged`),
  `acknowledged_file_id`, `acknowledged_revision`, `staged_file_id`, `staged_parent_file_id`,
  `staged_revision`, `staged_md5`, `staged_size`, `last_backup_at`, `pause` (`none` |
  `choice_required` | `remote_newer` | `baseline_missing` | `too_large`), `association` (`building` |
  `ready`), plus `association_revision` and `association_counts` (journal for task10). Unstamped;
  task1's coverage test allowlists it.
- `core/data/backup/BackupStateStore.kt` (dataset-scoped): typed read/observe and one method per
  transition, each a single SQL write: `create(owner, baseline, association)`, `stage(...)`,
  `acknowledgeStaged(now)`, `clearStaged()`, `pause(reason)`, `clearPause()`,
  `markAssociationReady(revision, counts)`. Absent row reads as `unknown` baseline.
- `core/model/backup/HeadAnalysis.kt` (pure):
  ```kotlin
  fun analyze(state: BackupStateSnapshot, files: List<SnapshotFile>, datasetId: DatasetId, localClean: Boolean): HeadDecision
  sealed interface HeadDecision {
    data class Publish(val parentFileId: String?) : HeadDecision
    data object UpToDate : HeadDecision
    data class ConfirmAcknowledged(val fileId: String) : HeadDecision // listing lacks it: get-by-ID first
    data class Pause(val reason: PauseReason) : HeadDecision
  }
  ```
  Rules (README head chain): heads = `Snapshot` files not named as parent by another `Snapshot`; a
  head equal to `staged_file_id` is ours; baseline `acknowledged(f)`: heads == {f} and no file of
  another dataset → `Publish(f)` (or `UpToDate` when clean); `f` absent → `ConfirmAcknowledged(f)`
  (the caller turns a 404 into `Pause(BaselineMissing)` when no heads exist, else
  `Pause(ChoiceRequired)`); `f` has a child and local is clean → `Pause(RemoteNewer)`; anything else
  → `Pause(ChoiceRequired)`. Baseline `empty`: no Tallybook file at all → `Publish(null)`; else
  `Pause(ChoiceRequired)`. Baseline `unknown` → `Pause(ChoiceRequired)`. `Protected`/`Retired` files
  are never heads.
- `retentionVictims(files, newHead): List<String>` (pure): own-chain ancestors beyond the new head's
  parent; never protected/retired/other branches.
- Tests: table-driven `analyze` and `retentionVictims` (single head, fork, foreign dataset, own staged
  head, pruned ancestors, protected/retired present, empty Drive, unknown baseline);
  `BackupStateStore` transitions on file-backed SQLDelight, migration 14 → 15.

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
