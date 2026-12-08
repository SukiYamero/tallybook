# Stage 2 / Task 9 — `BackupCycle`

Blocks: task10. Blocked by: task3, task5, task6, task8, stage-1/task13 (evidence).

## Goal

One backup cycle for one Google dataset, as a single suspend call: never uploads over a Drive state it
has not seen, acknowledges only verified bytes, survives process death at any step, and returns a
truthful outcome. It composes tested parts (snapshot store, codec, remote, tokens, state store, head
analysis) and adds only orchestration. Scheduling, triggers and status are task10.

## Files

- `core/model/backup/BackupStatus.kt`: `UpToDate(lastBackupAt)`, `Pending`, `BackingUp`,
  `ConsentRequired`, `Offline`, `Failed(reason, retryable)`, `ChoiceRequired`, `RemoteNewer`,
  `BaselineMissing`, `TooLarge`. Not UI text. Owned here, published by task10.
- `core/data/backup/BackupCycle.kt` (dataset-scoped, `Dataset.Google` only):
  ```kotlin
  class BackupCycle(...) {
    suspend fun run(): BackupStatus  // one full cycle; cancellable; never touches financial rows
  }
  ```
- Steps:
  1. Link is Google with `subject == owner.subject`, else return without Drive calls (status reflects
     sign-out). Pause gating is the caller's (task10).
  2. `VerifiedDriveTokens.forOwner(owner)`; `ConsentRequired`/`IdentityMismatch` → status, stop.
  3. Reconcile staged: `metadata(staged)`; `verifyUpload` match → `acknowledgeStaged`; 404 →
     `clearStaged`; mismatch → `delete`, and `clearStaged` only after 204/404.
  4. `list()`; `analyze(...)` (task8 rules, including the clean-device `RemoteNewer` rule).
     `ConfirmAcknowledged(f)` → `metadata(f)`: present → listing lag, `Pending`, no pause; 404 → the
     pause task8 names for that row. `Pause` → persist and return it. `UpToDate` → delete any
     `retentionVictims` left over, return `UpToDate`.
  5. `capture(owner, parent)`; `encode`; `TooLarge` → pause; `NotRestorable` → `Failed`, reported.
  6. `generateId`; `stage(id, parent, revision, md5, sha256, size)`; re-check link subject and session
     epoch; `create`. `Conflict` → step 3 on that ID.
  7. `verifyUpload(created, staged)` → `acknowledgeStaged(now)`; else step 3's mismatch path,
     `Failed(retryable = true)`.
  8. Delete `retentionVictims`; failures are retried by the next cycle's listing, never undo step 7.
- `verifyUpload` implements the chain fixed in [stage-1/task13](../../stage-1/task13/task.md): Drive
  `md5Checksum` + `size` → else `sha256Checksum` + `size` → else metadata `size` + download + local
  SHA-256. The branch the device evidence selected is the default path and has the request-count test;
  the others are covered by unit tests on fixtures.
- Errors: `Unauthorized` → `invalidate` + one retry (if task13 showed `clearToken` does not yield a
  fresh token, `ConsentRequired`); `RateLimited`/`Transient` via `withDriveBackoff`, then
  `Failed(retryable = true)`; `QuotaExceeded`/`PermissionDenied`/`Configuration` →
  `Failed(retryable = false)`; `Network` → `Offline`.
- Tests (androidHostTest, file-backed SQLDelight, fake remote and tokens): R+1 committed during upload
  stays dirty (only R acknowledged); kill after create (cancel, reopen database) → acknowledged by
  checksum without a second create; 404 on reconcile → new ID; failed delete keeps staged; every pause
  row from task8 issues zero creates/deletes; listing lag → no pause; clean device with the
  acknowledged file pruned and one newer head → `RemoteNewer`, zero writes; sign-out or another subject
  between stage and create → no create; token `sub` mismatch → no upload; consent required / offline
  leave local data untouched; each `verifyUpload` branch; a normal cycle makes ≤ 4 Drive calls (list,
  generateIds, create, delete) on the md5 branch. One integration test runs the production
  `DriveSnapshotRemote` on MockEngine end to end.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
The app is unchanged for the user (no Google dataset exists until task12).
