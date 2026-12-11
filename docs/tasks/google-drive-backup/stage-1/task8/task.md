# Stage 1 / Task 8 — `DatasetSession` and `ActiveDatasetController`

Blocks: task9. Blocked by: task6, task7.

## Goal

One app-level owner opens, switches, bumps and closes datasets in a safe order, so no job,
composable or repository touches a closed database and no late write lands in the next dataset.
Tests only; task9 wires it into the app.

## Context

- [README — Dataset session](../../README.md#dataset-session).
- Koin 4.2.2: `koin.createScope(scopeId, qualifier)`, `scope.declare(instance)`; `scope.close()` calls
  `onClose` on scoped instances; `get()` on a closed scope throws `ClosedScopeException`
  ([scopes](https://insert-koin.io/docs/reference/koin-core/scopes)). Confirm the signatures in the
  resolved sources and record them here.

## Files

- `core/data/dataset/DatasetSession.kt`:
  ```kotlin
  class DatasetSession internal constructor(
    val dataset: Dataset,
    val epoch: Long,
    val scope: Scope,           // `Dataset` declared; qualifier "DatasetScope"
    val jobs: CoroutineScope,   // SupervisorJob + injected IO dispatcher
  ) {
    val key: SessionKey       // (dataset.id, epoch)
    fun onForeground()            // calls every scoped SessionLifecycleListener (scope.getAll())
    fun onBackground()
  }
  interface SessionLifecycleListener { fun onForeground(); fun onBackground() }
  ```
  No listener is declared in stage 1; the sync coordinator is the first (stage-2/task18, which also adds `onOpen`).
- `core/data/dataset/ActiveDatasetController.kt` (app-level single):
  ```kotlin
  sealed interface ActiveDataset {
    data object None : ActiveDataset
    data class Open(val session: DatasetSession) : ActiveDataset
    data class Closing(val session: DatasetSession) : ActiveDataset
  }
  class ActiveDatasetController(...) {
    val active: StateFlow<ActiveDataset>
    suspend fun open(dataset: Dataset): DataOutcome<DatasetSession> // closes the current one first
    suspend fun bumpEpoch(): DataOutcome<DatasetSession>             // same scope/driver, new key
    suspend fun close()
    fun attachShell(key: SessionKey)   // from the shell's DisposableEffect
    fun releaseShell(key: SessionKey)  // from its onDispose
    internal fun currentScope(): Scope // the open session's scope, or the one being opened during `open`
  }
  ```
- Shell handshake (refcount per `SessionKey`, guarded by its own lock, independent of the operation
  mutex): `attachShell` increments, `releaseShell` decrements (never below zero; an unknown key is
  ignored). Activity recreation is release-then-attach of the same key while `Open`: no effect on the
  session. Close: publish `Closing(session)` → suspend until the refcount of that key is zero (zero
  already, e.g. Activity destroyed with the process alive, means no wait) → cancel and join `jobs` →
  `scope.close()` (the database's `onClose` closes the driver) → `None`. The wait has no timeout that
  could close under a live shell; it is cancellable, and a caller that cancels leaves the state
  `Closing` and the next `open`/`close` resumes the same wait. A frozen composition (Activity
  stopped) completes the wait when it resumes and leaves composition.
- `bumpEpoch`: publishes `Open` with a new key on the same scope (the old key's shell disposes, the
  new one attaches); no driver close.
- `open` (serialized by the operation `Mutex`): close the current session as above, create the scope,
  declare the `Dataset`, run the scoped `LocalDataBootstrapper` (in stage 1 it may still be global;
  resolve through the scope either way), prepare `ChangeClock`, then publish `Open`. A failed bootstrap
  closes the half-open scope and returns the failure with state `None`.
- A minimal test-only scope declaration (database + one repository); task9/task12 add the real ones.
- Tests (androidHostTest, JDBC-backed test `DatabaseDriverFactory` on real temp files):
  open guest → write → open Google → empty, guest driver closed; a job suspended in A resumes after the
  switch and its write fails and is absent from B; close waits for an attached shell and proceeds on
  release; recreation (release + attach same key) while `Open` does not close; close with no attached
  shell proceeds immediately; refcount 2 (two attached hosts) needs both releases; cancelling a waiting
  close and calling `open` again completes the close first; `bumpEpoch` keeps driver and data with a
  new key; failed bootstrap leaves `None` and no open driver; concurrent `open` calls serialize.

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
