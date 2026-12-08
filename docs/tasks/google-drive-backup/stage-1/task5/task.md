# Stage 1 / Task 5 — `DatasetSession` and `ActiveDatasetController`

Blocks: task6. Blocked by: task3, task4.

## Goal

One app-level owner opens, switches, reopens and closes datasets in a safe order, so no job,
composable or repository can touch a closed database and no late write lands in the next dataset.

## Context

- [README — Dataset session](../../README.md#dataset-session).
- Koin 4.2.2 (resolved): `koin.createScope(scopeId, qualifier)`, `scope.declare(instance)`,
  `scope.close()` calls `onClose` on scoped instances; a closed scope throws `ClosedScopeException` on
  `get()` ([scopes](https://insert-koin.io/docs/reference/koin-core/scopes)). Confirm the exact
  signatures in the resolved sources and record them here.

## Files

- Create `core/data/dataset/DatasetSession.kt`:
  ```kotlin
  class DatasetSession internal constructor(
    val dataset: Dataset,
    val epoch: Long,
    val scope: org.koin.core.scope.Scope, // has `dataset` declared; qualifier `DatasetScope`
    val jobs: CoroutineScope,              // SupervisorJob + injected IO dispatcher
  ) { val key: SessionKey } // (dataset.id, epoch)
  ```
- Create `core/data/dataset/ActiveDatasetController.kt` (app-level single):
  ```kotlin
  sealed interface ActiveDataset {
    data object None : ActiveDataset
    data class Open(val session: DatasetSession) : ActiveDataset
    data class Closing(val session: DatasetSession) : ActiveDataset
  }
  class ActiveDatasetController(koin, dispatcher, ...) {
    val active: StateFlow<ActiveDataset>
    suspend fun open(dataset: Dataset): DataOutcome<DatasetSession> // closes the current one first
    suspend fun bumpEpoch(): DataOutcome<DatasetSession>             // same scope and driver, new key (in-place restore)
    suspend fun close()
    fun onShellReleased(key: SessionKey)                              // called by the shell's onDispose
  }
  ```
  Serialized by a `Mutex`. Close order: publish `Closing` → await `onShellReleased(key)` if a shell for
  that key was attached (`onShellAttached(key)`), with no timeout-based fallback that could close under
  a live shell → cancel and join `jobs` → `scope.close()` (the database declaration's `onClose` closes
  the driver) → `None`. `open` then creates the scope, declares the `Dataset`, resolves and runs the
  scoped `LocalDataBootstrapper`, prepares `ChangeClock`, and only then publishes `Open`; a failed
  bootstrap closes the half-open scope and returns the failure.
- A minimal `datasetScope` Koin declaration for this task's tests only (the database and one
  repository); task6 moves the real definitions.
- Tests (androidHostTest, JDBC-backed test `DatabaseDriverFactory` writing real temp files):
  open guest → write → open Google → empty, guest scope closed; a job suspended in session A resumes
  after the switch and its write fails (closed scope/driver) and is absent from B; close waits for
  `onShellReleased`; `bumpEpoch` keeps the same driver and data with a new key; failed bootstrap leaves
  `None` and no open driver; concurrent `open` calls serialize.

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
