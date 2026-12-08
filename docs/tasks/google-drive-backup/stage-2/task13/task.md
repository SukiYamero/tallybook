# Stage 2 / Task 13 — Listing analysis and compaction plan (pure)

Blocks: task16, task17. Blocked by: task1, task10.

## Goal

Decide, from one Drive listing and the local bookkeeping, what this device may do — apply, publish,
compact, or stop — as a pure, table-tested function. Nothing here does I/O.

## Files

- `core/model/sync/ListingAnalysis.kt`:
  ```kotlin
  fun analyze(input: ListingInput): ListingDecision
  data class ListingInput(
    val files: List<SyncFile>, val datasetId: DatasetId,
    val applied: Set<String>, val quarantined: Set<String>,
    val knownManifests: Map<String, Set<String>>, // base ID → file IDs, for bases this database applied
    val lastKnownBases: Set<String>, val stagedFileId: String?, val maxFormatVersion: Int,
  )
  sealed interface ListingDecision {
    data class UpdateRequired(val fileIds: List<String>) : ListingDecision
    data class ChoiceRequired(val reason: ChoiceReason) : ListingDecision // OtherDataset | UnreadableBase | NotYetMergeable
    data class ConfirmBasesMissing(val baseIds: Set<String>) : ListingDecision // caller: get-by-ID each
    data class NeedsFirstBase(val manifest: List<String>) : ListingDecision
    data class Ready(
      val toApply: List<SyncFile.Recognized>, val currentBases: List<String>,
      val protectionBases: List<String>, val uncoveredChanges: List<SyncFile.Recognized>,
      val unreadableChanges: List<String>,
    ) : ListingDecision
  }
  fun compactionDue(ready: ListingDecision.Ready, baseBytes: Long): Boolean
  fun planCompaction(ready: ListingDecision.Ready): CompactionPlan? // null unless caught up and ≤ 8 current bases
  data class CompactionPlan(val manifest: List<String>, val download: List<String>, val supersedes: List<String>, val cleanup: List<String>)
  ```
- Rules, in precedence order ([README — Drive layout](../../README.md#drive-layout),
  [Sync cycle](../../README.md#sync-cycle)):
  1. any `Unrecognized` file, or a `Recognized` one with `formatVersion > maxFormatVersion` →
     `UpdateRequired` (whatever its dataset);
  2. a `Recognized` file of another `datasetId` → `ChoiceRequired(OtherDataset)`; an `Unreadable` or
     quarantined base of this dataset → `ChoiceRequired(UnreadableBase)`;
  3. no base of this dataset listed (the staged file counts as listed) and `lastKnownBases` not empty
     → `ConfirmBasesMissing(lastKnownBases)` (the caller confirms 404 for each and needs two
     consecutive cycles before pausing `backups_missing`);
  4. stage 2 only: an unapplied, unquarantined file of this dataset → `ChoiceRequired(NotYetMergeable)`
     (stage 3 replaces this rule with apply);
  5. no base of this dataset listed and `lastKnownBases` empty → `NeedsFirstBase(manifest = listed
     files of this dataset that are in `applied`)` — never a file this database did not apply;
  6. otherwise `Ready`: current bases = bases not in any listed base's `supersedes`; protection = bases
     superseded by a current one; uncovered changes = changes not in a known manifest of a current
     base; `unreadableChanges` = `Unreadable` or quarantined changes (skipped, kept); `toApply` = the
     unapplied rest, current bases first (always empty in stage 2 because of rule 4).
- `compactionDue`: uncovered changes ≥ 50, or their summed `size` ≥ max(256 KiB, baseBytes / 2).
- `planCompaction`: only when `toApply` and `unreadableChanges` are empty; manifest = every listed
  file of this dataset; download = current bases + uncovered changes (protection bases are covered by
  a current base); supersedes = the current bases; cleanup = manifest minus the current bases.
- Tests: one table row per rule and precedence pair; a single device's normal life (first base,
  changes, compaction, protection kept, older protection in the next cleanup); two current bases
  folded by the plan; a change listed after the plan is absent from it; more than 8 current bases (no
  plan); staged base during reconcile; an unreadable change skipped and blocking compaction; a
  database that never applied a listed file never puts it in a first base's manifest; an empty
  listing with known bases asks for confirmation instead of `NeedsFirstBase`.

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
