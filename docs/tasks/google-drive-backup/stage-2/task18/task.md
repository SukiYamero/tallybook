# Stage 2 / Task 18 — `SyncCoordinator`: triggers, throttle, status

Blocks: task22, task25, task27, task28. Blocked by: task12, task16, task17, task19, stage-1/task8.

## Goal

Run `SyncCycle` at the right moments, never twice at once, never on a request storm, and expose one
status per Google session; flush a dirty dataset when the app leaves the foreground.

## Files

- Stage-1 contract extension: `SessionLifecycleListener` gains `fun onOpen()` (called by the
  controller after it publishes `Open`, before any shell attaches), with a default no-op; one test in
  the controller suite.
- `core/data/sync/SyncCoordinator.kt`, declared in the dataset scope for `Dataset.Google` only, as a
  `SessionLifecycleListener`, running on the session's `jobs`:
  ```kotlin
  class SyncCoordinator(...) : SessionLifecycleListener {
    val status: StateFlow<SyncStatus>
    suspend fun backUpNow(): SyncStatus  // re-evaluates any persisted pause; bypasses the throttle
    suspend fun backUpAgain(): SyncStatus // D3 "Volver a respaldar", under the same mutex (task25)
    override fun onOpen()                // starts collecting triggers
    override fun onForeground()
    override fun onBackground()
  }
  ```
- Change source: `Sync.sq` `changeSignal`, a query that reads `max(updated_at)` of every stamped table,
  observed as a Flow (SQLDelight notifies it on any repository write; inserts made by triggers into
  `sync_outbox` do not notify SQLDelight listeners), debounced 5 s after the last emission, then an
  outbox read.
- Triggers ([README — Sync coordinator](../../README.md#sync-coordinator)):
  - changes: `Full` if 5 minutes passed since `last_publish_at`, else one `Full` at the window end;
  - `onForeground` (including the first): `Full` if the throttle allows, else `CheckOnly`;
  - `NetworkMonitor` false → true: the same, but only if dirty, the last cycle ended `Offline` or
    `DriveFull`, or the last successful listing (kept in memory, absent after process start) is more
    than 5 minutes old; otherwise nothing (README: flapping networks);
  - `onBackground` (ON_STOP) when dirty (outbox non-empty or no verified base) or a debounce is
    pending: cancel the debounce, `PublishOnly` at once (best effort) — unless an upload completed
    less than 60 s ago and the dataset has a verified base and nothing staged; then one `PublishOnly`
    at the 60 s mark (README: why 60 s), cancelled by an earlier cycle;
  - `backUpNow`: clear the pause, `Full` at once.
- One cycle at a time (`Mutex`); a trigger during a cycle schedules exactly one more. A persisted
  pause blocks change, network and background triggers; `backUpNow` and `onForeground` re-evaluate it
  (clear, then run the cycle, which re-pauses if the condition holds); `drive_full` is also
  re-evaluated when connectivity returns.
- `status` starts from `SyncStateStore` (last backup time, pause, dirty) and then follows each cycle's
  result, with `BackingUp` while one runs. `failure_streak` counts consecutive identical non-retryable
  failures.
- Dataset-scope module: cycle, verifier, clock guard, compactor and coordinator definitions.
- Telemetry (task19): breadcrumb `Pause(reason)`; event `REPEATED_FAILURE` when `failure_streak`
  reaches 3.
- Tests (androidHostTest, virtual time): a repository write wakes the debounce; a burst of edits
  coalesces into one cycle; a trigger during a cycle → exactly one more; the throttle holds a second
  change upload and runs it at the window end; ON_STOP and Back up now bypass it; ON_STOP never
  compacts; ON_STOP when clean runs nothing; dirty right after association (no verified base) flushes;
  ten connectivity flips on a clean, recently listed dataset make zero Drive calls, while a dirty one
  or one that ended `Offline` runs a cycle; edit → ON_STOP → edit → ON_STOP within 60 s of an upload
  produces one change file at the 60 s mark, and ON_STOP more than 60 s after the last upload
  publishes at once; a paused coordinator ignores change and network triggers but `backUpNow` and foreground
  re-evaluate; `drive_full` resumes on connectivity and foreground, not on edits; session close
  cancels an in-flight cycle; zero Drive calls per mutation while offline.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
The app is unchanged for the user (no Google dataset exists until task22).

## Inputs as built (tasks 11, 15, 16, 17)

- Bindings this task adds to the dataset scope: `VerifiedDriveTokens` (needs a `GoogleApiTransport`
  over `createGoogleHttpClient`; Android only, iOS keeps the unsupported client), the `SyncRemote`
  binding already exists app-level on Android (`GoogleAccessModule.android.kt`), `UploadVerifier`,
  `OwnerDrive`, `CycleContext` (with `sessionIsCurrent` checking this session's epoch and the
  `SyncCompactor` as `CompactionHook`), `PublicationPreparer`, `ListingInspector`, `CycleChecks`,
  `CyclePublisher`, `CycleMaintenance`, `SyncCycle`, `SyncCompactor`, `SyncCoordinator`
  (`ClockGuard`, `SyncStateStore`, `SyncLocalStore`, `SyncCodec` are already bound).
- `SyncCycle` never clears a persisted pause: the coordinator clears it before a re-evaluating run
  (`backUpNow`, foreground, connectivity for `drive_full`).
- `recordFailure` / `clearFailure` and the `REPEATED_FAILURE` event (streak 3) live here, keyed on the
  cycle's `Failed(reason, retryable = false)` results.
- A local database exception propagates out of `SyncCycle.run`; the coordinator catches it (never
  `CancellationException`), reports it and maps it to `Failed`.

## As built

- `SyncCoordinator` (internal) is a `SessionLifecycleListener` run by one loop over a `Channel` of
  `SyncEvent`s on the session's `jobs`: cycles never overlap and everything that arrives while one
  runs (or in the same instant) becomes exactly one more cycle of the strongest mode asked. Rules live
  in `SyncTriggers`, timers (debounce 5 s, upload window 5 min, ON_STOP hold 60 s) in `SyncTimers`,
  process memory (status, connectivity, last result, last listing) in `SyncMemory`, pure rules in
  `SyncPolicy.kt`, the failure streak in `FailureStreak`.
- `SessionLifecycleListener.onOpen()` is called by `ActiveDatasetController.openLocked` after `Open`
  is published (not by `bumpEpoch`). The controller now creates the session `jobs` before the
  bootstrap and declares them in the scope under `sessionJobsQualifier`; `openEpoch(scope)` answers
  the epoch of the open session owning a scope.
- The listener binding is `scoped<SessionLifecycleListener>(named("SyncLifecycle"))`: the coordinator
  for `Dataset.Google`, `SessionLifecycleListener.None` for a guest. `getAll` does not match the
  coordinator's own definition by subtype, so a guest scope never builds it.
- `SyncStateStore.changes()` is the `Sync.sq` `changeSignal` flow (never executed, first emission
  dropped). `GoogleApiTransport` is an app-level Android binding next to `SyncRemote`; iOS has none.
- Automatic triggers make no Drive call while the platform reports offline (status `Offline`);
  `backUpNow` and `backUpAgain` always run. A cycle is skipped when the session is not open, and
  `SyncSession.pin()` fixes the epoch the cycle's `sessionIsCurrent` compares against.
