# Stage 2 / Task 15 — Upload verification and staged reconcile

Blocks: task16, task17. Blocked by: task1, task7, task10, task19, stage-1/task13 (evidence).

## Goal

Decide whether bytes Drive holds are exactly the bytes this device staged, and settle an upload whose
outcome is unknown, without ever deleting anything but the device's own staged file.

## Files

- `core/data/sync/UploadVerifier.kt`:
  ```kotlin
  suspend fun verify(grant: DriveAccessGrant, created: SyncFile.Recognized?, fileId: String, staged: Digests): VerifyResult // Match | Mismatch | Missing
  suspend fun reconcileStaged(grant: DriveAccessGrant): ReconcileResult // Acknowledged | Discarded | Pending(error)
  ```
  - `verify` implements the chain fixed in [stage-1/task13](../../stage-1/task13/task.md): Drive
    `md5Checksum` + `size` → else `sha256Checksum` + `size` → else metadata `size` + download + local
    SHA-256. The branch the device evidence selected is the default path.
  - `reconcileStaged`: nothing staged → `Acknowledged` no-op; `metadata(staged)`; `Match` →
    `SyncStateStore.acknowledgeStaged()` (with the persisted plan); 404 → `clearStaged`; mismatch →
    `delete`, then `clearStaged` only after 204/404; any other error leaves everything staged.
- Telemetry (task19): `UPLOAD_VERIFY_FAILED` with the branch as reason.
- Tests (androidHostTest, file-backed DB, fake remote): each branch match/mismatch/missing; kill
  after create (cancel, reopen database) → acknowledged by checksum without a second create; a staged
  base acknowledged after a crash installs its manifest and cleanup set; 404 → cleared; failed delete
  keeps staged; request count per branch.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
