# Stage 2 / Task 17 — `SyncCompactor`: compaction and cleanup

Blocks: task18, task26, task28. Blocked by: task3, task4, task5, task7, task8, task10, task13, task15,
task16, task19.

## Goal

Replace many files with one verified base and delete only what that base provably contains. This is
the only code that deletes data from Drive; every step is persisted so a crash resumes or abandons
without loss.

## Files

- `core/data/sync/SyncCompactor.kt` (dataset-scoped), called by `SyncCycle` step 8:
  ```kotlin
  class SyncCompactor(...) {
    suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus
    suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus // deletes the persisted sync_cleanup set
  }
  ```
- `compact`, following [README — Compaction and cleanup](../../README.md#compaction-and-cleanup)
  (the plan comes from a listing taken by the cycle right before this call):
  1. Precondition re-check in one read transaction: outbox empty, no pause, nothing staged.
  2. For each `plan.download` file: `download` (cap), `decode` with its `sha256`; fold the aggregates
     with `SyncMerge.merge` into a sorted map (from Drive's bytes only). A 404 aborts with no state
     change. A digest or decode failure quarantines the file, pauses `could_not_verify` and reports.
  3. `localHash()`; outbox no longer empty → abort (an edit arrived; retried after the next publish).
     `CanonicalContent.hash(new) != local.hash` → wait a short delay, re-list, and if a new plan
     exists retry once from step 2; a second mismatch → pause `could_not_verify`, report
     `HASH_MISMATCH` (counts only), delete nothing.
  4. Encode the base (manifest, supersedes, `contentHash`); `generateIds`; `stage` it with its plan
     (`compaction_phase = uploading`); create; `UploadVerifier.verify`; `acknowledgeStaged()` installs
     manifest, applied set, verified base and cleanup set in one transaction (`compaction_phase =
     cleaning`). A failed verification deletes the staged base and leaves every other file.
  5. Delete each cleanup file; 204/404 removes it from the set; other errors keep it for the next
     cycle's `cleanUp`. Phase back to `none` when the set is empty.
- Crash handling: phase `uploading` with a staged base → the cycle's reconcile acknowledges it with
  its persisted plan (installing the cleanup set) or discards it (nothing was deleted); phase
  `cleaning` → `cleanUp`.
- Telemetry (task19): breadcrumbs `CompactionStart(files)`, `CompactionVerified`, `Cleanup(deleted,
  pending)`; events `HASH_MISMATCH`, `COMPACTION_ABORTED` (reason: `download_missing`,
  `decode_failed`, `outbox_changed`, `verify_failed`), `MERGE_INVARIANT` when the folded content fails
  its own encode/decode check.
- Tests (androidHostTest, file-backed DB, fake Drive): normal compaction (base + 3 changes → new base,
  changes deleted, old base kept as protection and not downloaded); second compaction deletes the
  older protection; kill at each checkpoint and reopen → consistent state, no file deleted before the
  new base is acknowledged, no duplicate base; a change uploaded by a fake other writer after the plan
  survives; 404 during download aborts with no deletion; a corrupted file is quarantined and pauses; a
  forced mismatch retries once after a re-list, then pauses with zero deletes; failed upload
  verification removes only the new base; a failed delete is retried next cycle; two current bases are
  folded and both superseded.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
