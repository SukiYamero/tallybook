# Stage 2 / Task 16 — `SyncCycle`: publish

Blocks: task17, task18, task26. Blocked by: task5, task7, task8, task10, task11, task13, task14, task15,
task19.

## Goal

One publish cycle for one Google dataset, as a single suspend call: never uploads to an account,
dataset or format it has not checked, acknowledges only verified bytes, and returns a truthful status.
It orchestrates tested parts and adds no rule of its own. Applying other devices' files is stage 3;
compaction is task17, invoked at the end.

## Files

- `core/data/sync/SyncCycle.kt` (dataset-scoped, `Dataset.Google` only):
  ```kotlin
  class SyncCycle(...) {
    suspend fun run(mode: CycleMode): SyncStatus // Full | PublishOnly (ON_STOP) | CheckOnly (throttled)
  }
  ```
- Steps ([README — Sync cycle](../../README.md#sync-cycle)), each followed by
  `checkpoints.reached(...)`:
  1. Link is Google with `subject == owner.subject`, else return without Drive calls. Pause gating is
     the caller's (task18).
  2. `VerifiedDriveTokens.forOwner(owner)`; `ConsentRequired`/`IdentityMismatch` → status, stop.
  3. `UploadVerifier.reconcileStaged`; `Pending` → status from its error, stop.
  4. `list()`; `ClockGuard.check(serverTime)`: `DeviceClockOff` → pause `check_date`, stop; then
     `repairFutureStamps`. `analyze`:
     - `UpdateRequired`/`ChoiceRequired` → persist pause, stop;
     - `ConfirmBasesMissing(ids)` → `metadata` each: any present → listing lag, `Pending`, stop; all
       404 → `missingObserved()`; the second consecutive observation pauses `backups_missing`;
     - otherwise `missingCleared()` and `recordListing(current bases)`.
  5. Unless `CheckOnly`: `NeedsFirstBase` → `captureBase`; `Ready` with outbox → `captureChanges`;
     nothing to publish → step 8.
  6. `encode` (a base gets `contentHash` and the decision's manifest); `TooLarge` → pause, stop;
     `NotRestorable` → `Failed`, reported. `generateIds(1)`; `stage(...)`; re-check link subject and
     session epoch; `create`. `Conflict` → step 3 on that ID.
  7. `UploadVerifier.verify` → `acknowledgeStaged`; else step 3's mismatch path,
     `Failed(retryable = true)`.
  8. `Full` only: pending `sync_cleanup` → `SyncCompactor.cleanUp`; then re-list and, if
     `compactionDue` and a plan exists, `SyncCompactor.compact` (task17).
- Errors: `Unauthorized` → `invalidate` + one retry (if stage-1/task13 showed `clearToken` does not
  yield a fresh token, `ConsentRequired`); `RateLimited`/`Transient` via `withDriveBackoff`, then
  `Failed(retryable = true)`; `StorageFull` → pause `drive_full` and `DriveFull` (no retry loop, no
  free-space pre-check); `PermissionDenied`/`Configuration` → `Failed(retryable = false)`;
  `Network` → `Offline`. No step changes financial rows.
- Telemetry (task19): breadcrumbs `CycleStart`, `CycleEnd(step reached, status)`; events
  `NEWER_FORMAT`, `DRIVE_FULL`, and `BASE_SIZE_2MIB`/`4MIB` when an acknowledged base first crosses a
  threshold (`raiseBaseSizeAlert` in the same write as the acknowledgement).
- Tests (androidHostTest, file-backed SQLDelight, fake remote and tokens): first base then a change
  file; an edit during upload stays in the outbox and publishes next; every pause decision issues zero
  creates/deletes; one empty listing → `Pending`, two → `BackupsMissing`; clock skew → `CheckDate`;
  sign-out or another subject between stage and create → no create; token `sub` mismatch → no upload;
  consent required / offline / Drive full leave local data untouched (`storageQuotaExceeded` →
  `DriveFull`, zero retries); `CheckOnly` lists but never creates; `PublishOnly` never compacts; a
  normal cycle makes ≤ 3 Drive calls (list, generateIds, create) on the md5 branch; each telemetry
  signal fires once. One integration test runs the production `DriveSyncRemote` on MockEngine end to
  end.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
The app is unchanged for the user (no Google dataset exists until task22).
