# Stage 2 / Task 9 — `BackupCoordinator`

Blocks: task10, task11. Blocked by: task3, task5, task6, task7, task8.

## Goal

The single owner of publication for one Google dataset session: never uploads over a Drive state it
has not seen, acknowledges only verified bytes, survives process death at any step, and reports a
truthful status. It composes tested parts (snapshot store, codec, remote, tokens, state store, head
analysis); it adds orchestration only.

## Files

- `core/model/backup/BackupStatus.kt`: `UpToDate(lastBackupAt)`, `Pending`, `BackingUp`,
  `ConsentRequired`, `Offline`, `Failed(reason, retryable)`, `ChoiceRequired`, `RemoteNewer`,
  `BaselineMissing`, `TooLarge`. Not UI text.
- `core/data/backup/BackupCoordinator.kt`, created in the dataset scope for `Dataset.Google` only and
  started on the session's `jobs` scope:
  ```kotlin
  class BackupCoordinator(...) {
    val status: StateFlow<BackupStatus>
    fun start()                          // triggers below; cancelled with the session
    suspend fun backUpNow(): BackupStatus // manual; re-evaluates any pause
    fun onForeground()                   // from the session's LifecycleResumeEffect hook
  }
  ```
- Triggers: dataset table-change notifications debounced ~5 s before reading the revision; foreground;
  `NetworkMonitor` false → true; Back up now. One cycle at a time (`Mutex`); a trigger during a cycle
  schedules exactly one more.
- Cycle:
  1. Link is Google with `subject == owner.subject`, else stop (status reflects sign-out). A persisted
     pause stops automatic triggers; `backUpNow` and foreground re-evaluate from step 2.
  2. `VerifiedDriveTokens.forOwner(owner)`; `ConsentRequired`/`IdentityMismatch` → status, stop.
  3. Reconcile staged: `metadata(staged)`; md5+size match → `acknowledgeStaged`; 404 →
     `clearStaged`; mismatch → `delete`, and `clearStaged` only after 204/404.
  4. `list()`; `analyze(...)`. `ConfirmAcknowledged(f)` → `metadata(f)`: present → treat as listing
     lag, status `Pending`, retry later; 404 → as HeadAnalysis says. `Pause` → persist and report.
     `UpToDate` → status, then delete any `retentionVictims` left over.
  5. `capture(owner, parent)`; `encode`; `TooLarge` → pause; `NotRestorable` → `Failed`, reported.
  6. `generateId`; `stage(...)`; re-check link subject and session epoch; `create`. `Conflict` →
     step 3 on that ID.
  7. md5/size equal staged → `acknowledgeStaged(now)`; else step 3's mismatch path, `Failed(retryable)`.
  8. Delete `retentionVictims`; failures are retried by the next cycle's listing, never block step 7.
  Errors: `Unauthorized` → `invalidate` + one retry; `RateLimited`/`Transient` via `withDriveBackoff`,
  then `Failed(retryable = true)`; `QuotaExceeded`/`PermissionDenied`/`Configuration` →
  `Failed(retryable = false)`; `Network` → `Offline`. No step changes local financial rows.
- Session wiring in the dataset scope; the coordinator is closed with the session (an in-flight create
  may still land: step 3 reconciles it).
- Tests (androidHostTest, file-backed SQLDelight, fake remote and tokens, virtual time): debounce
  coalesces a burst into one cycle; R+1 during upload stays dirty and uploads next; kill after create
  (cancel, reopen database) → acknowledged by md5 without a second create; 404 on reconcile → new ID;
  failed delete keeps staged; every pause case from HeadAnalysis issues zero creates/deletes; listing
  lag → no pause; sign-out or another subject between stage and create → no create; token `sub`
  mismatch → no upload; consent required / offline leave local data untouched; a normal cycle makes
  ≤ 4 Drive calls (list, generateIds, create, delete). One integration test runs the production
  `DriveSnapshotRemote` on MockEngine end to end.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
