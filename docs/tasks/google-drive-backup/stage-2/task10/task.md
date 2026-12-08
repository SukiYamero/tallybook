# Stage 2 / Task 10 — `BackupCoordinator`: triggers, scheduling and status

Blocks: task12, task14. Blocked by: task7, task9.

## Goal

Run `BackupCycle` at the right moments, never twice at once, never on a request storm, and expose
one status per Google session. Also flush a dirty dataset when the app leaves the foreground.

## Files

- `core/data/backup/BackupCoordinator.kt`, declared in the dataset scope for `Dataset.Google` only, as
  a `SessionLifecycleListener` (stage-1/task8), started on the session's `jobs`:
  ```kotlin
  class BackupCoordinator(...) : SessionLifecycleListener {
    val status: StateFlow<BackupStatus>
    fun start()                           // collects triggers; cancelled with the session
    suspend fun backUpNow(): BackupStatus // manual; re-evaluates any persisted pause
    override fun onForeground()
    override fun onBackground()
  }
  ```
- Triggers:
  - dataset table-change notifications, debounced ~5 s after the last one, then a revision read;
  - `onForeground` (shell resume, including the first);
  - `NetworkMonitor` false → true;
  - `backUpNow`;
  - `onBackground` (ON_STOP): if the dataset is dirty or a debounce is pending, cancel the debounce and
    start a cycle at once. Best effort: if the process is killed, the next session's first foreground
    cycle uploads.
- One cycle at a time (`Mutex`); a trigger during a cycle schedules exactly one more. A persisted
  pause blocks change, network and background triggers; `backUpNow` and `onForeground` re-evaluate it
  (clear, then run the cycle, which re-pauses if the condition holds).
- `status` starts from `BackupStateStore` (last backup time, pause, dirty) and is then updated from
  each cycle's result and `BackingUp` while one runs.
- Dataset-scope module: the cycle and coordinator definitions; `start()` on session open.
- Tests (androidHostTest, virtual time, fake cycle where useful and the real one once): a burst of
  edits coalesces into one cycle; a trigger during a cycle → exactly one more; ON_STOP with a pending
  debounce runs immediately; ON_STOP when clean runs nothing; a paused coordinator ignores change and
  network triggers but `backUpNow` and foreground re-evaluate; session close cancels an in-flight cycle
  (an in-flight create may still land: the next session's step 3 reconciles it); zero Drive calls per
  mutation while offline.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
The app is unchanged for the user (no Google dataset exists until task12).
