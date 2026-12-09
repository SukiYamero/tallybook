package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.sync.AssociationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.Koin
import org.koin.core.scope.Scope

sealed interface ActiveDataset {
  data object None : ActiveDataset

  data class Open(val session: DatasetSession) : ActiveDataset

  data class Closing(val session: DatasetSession) : ActiveDataset
}

/**
 * The only owner that opens, bumps and closes [DatasetSession]s. A close is two-phase: it publishes
 * [ActiveDataset.Closing] so the shell leaves composition, waits until every attached shell host
 * released the session key, and only then cancels the jobs and closes the scope and its driver.
 */
class ActiveDatasetController(
    private val koin: Koin,
    private val ioDispatcher: CoroutineDispatcher,
    private val openPolicy: OpenPolicy = OpenPolicy.AllowAll,
    private val bootstrap: suspend (Scope) -> DataOutcome<Unit> = {
      it.get<LocalDataBootstrapper>().initialize()
    },
) {
  val active: StateFlow<ActiveDataset>
    field = MutableStateFlow<ActiveDataset>(ActiveDataset.None)

  private val operations = Mutex()

  // Lock-free counts: shell hosts attach and release from the main thread while close waits here.
  private val shellRefs = MutableStateFlow<Map<SessionKey, Int>>(emptyMap())

  // Only read and written under [operations]; epochs never repeat so a key identifies one shell.
  private var lastEpoch = 0L

  /**
   * Holds the session for a shell host; true only while the session with [key] is
   * [ActiveDataset.Open]. A false result leaves nothing to release and the shell must not resolve
   * anything from its scope.
   */
  fun attachShell(key: SessionKey): Boolean {
    shellRefs.update { refs -> refs + (key to (refs[key] ?: 0) + 1) }
    // Count first, then look: a close publishes Closing before it counts, so either this look sees
    // Closing or that count sees this shell. Looking first would let a close finish in between.
    val open = (active.value as? ActiveDataset.Open)?.session?.key == key
    if (!open) releaseShell(key)
    return open
  }

  fun releaseShell(key: SessionKey) {
    shellRefs.update { refs ->
      when (val count = refs[key]) {
        null -> refs
        1 -> refs - key
        else -> refs + (key to count - 1)
      }
    }
  }

  /**
   * Closes the current session, then opens and bootstraps [dataset] with [access]. A combination
   * that cannot exist, and a dataset the [OpenPolicy] refuses, fail before anything is closed.
   */
  suspend fun open(dataset: Dataset, access: DatasetAccess): DataOutcome<DatasetSession> =
      operations.withLock {
        openPolicy.refusing(dataset, access)?.let {
          return@withLock it
        }
        closeCurrent()
        openLocked(dataset, access)
      }

  /**
   * Returns the open session when it already holds [dataset] with [access], else opens it. The
   * check and the open share the operation lock so concurrent callers never re-key each other's
   * session.
   */
  suspend fun ensureOpen(dataset: Dataset, access: DatasetAccess): DataOutcome<DatasetSession> =
      operations.withLock {
        openPolicy.refusing(dataset, access)?.let {
          return@withLock it
        }
        val current = (active.value as? ActiveDataset.Open)?.session
        if (current != null && current.dataset == dataset && current.access == access) {
          DataOutcome.Success(current)
        } else {
          closeCurrent()
          openLocked(dataset, access)
        }
      }

  /**
   * The epoch of the open session that owns [scope], `null` when that scope is not the open one
   * (closing, closed or replaced). A bump changes the epoch but keeps the scope.
   */
  fun openEpoch(scope: Scope): Long? =
      (active.value as? ActiveDataset.Open)?.session?.takeIf { it.scope === scope }?.epoch

  /** Publishes a new key on the open session's scope; the driver stays open. */
  suspend fun bumpEpoch(): DataOutcome<DatasetSession> = operations.withLock {
    val current = active.value as? ActiveDataset.Open
    if (current == null) {
      DataOutcome.Failure(DataError.InvalidInput("No open dataset session to bump"))
    } else {
      val bumped =
          with(current.session) { DatasetSession(dataset, access, ++lastEpoch, scope, jobs) }
      active.value = ActiveDataset.Open(bumped)
      DataOutcome.Success(bumped)
    }
  }

  suspend fun close() {
    operations.withLock { closeCurrent() }
  }

  // Every step is idempotent: a cancelled close leaves Closing and the next call resumes it here.
  private suspend fun closeCurrent() {
    val session =
        when (val current = active.value) {
          ActiveDataset.None -> return
          is ActiveDataset.Open -> current.session.also { active.value = ActiveDataset.Closing(it) }
          is ActiveDataset.Closing -> current.session
        }
    // Every epoch of a session shares its scope, and closed sessions leave no keys behind, so a
    // dataset ID identifies the shells that still use this scope, including superseded keys.
    shellRefs.first { refs -> refs.keys.none { it.datasetId == session.key.datasetId } }
    session.jobs.coroutineContext.job.cancelAndJoin()
    // A driver that fails to close must not pin the controller in Closing: the scope is already
    // marked closed, so no caller could retry the close.
    runCatching { withContext(ioDispatcher) { if (!session.scope.closed) session.scope.close() } }
        .onFailure { if (it is CancellationException) throw it }
    active.value = ActiveDataset.None
  }

  /**
   * A `building` Google dataset is never a session: it holds Drive rows plus a copy of the guest,
   * which is what lets startup recovery delete it. The check runs before the bootstrap so nothing
   * is written to the file. A dataset without a `sync_state` row opens as any other.
   */
  private fun isBuilding(dataset: Dataset, scope: Scope): Boolean =
      dataset is Dataset.Google &&
          SyncStateStore(scope.get<TallybookDatabase>(), ioDispatcher).current()?.association ==
              AssociationState.Building

  // A thrown bootstrap becomes a local failure: driver creation errors surface from the scope.
  @Suppress("TooGenericExceptionCaught")
  private suspend fun openLocked(
      dataset: Dataset,
      access: DatasetAccess,
  ): DataOutcome<DatasetSession> {
    val epoch = ++lastEpoch
    val scope = koin.createScope("dataset-${dataset.id}-$epoch", datasetScopeQualifier)
    // Declared before the bootstrap so scoped components can run on the session's jobs.
    val jobs = CoroutineScope(SupervisorJob() + ioDispatcher)
    var opened = false
    try {
      val outcome =
          try {
            withContext(ioDispatcher) {
              scope.declare<Dataset>(dataset)
              scope.declare<DatasetAccess>(access)
              scope.declare<CoroutineScope>(jobs, qualifier = sessionJobsQualifier)
              if (isBuilding(dataset, scope)) {
                DataOutcome.Failure(DataError.DatasetBuilding())
              } else {
                bootstrap(scope)
              }
            }
          } catch (error: CancellationException) {
            throw error
          } catch (error: Exception) {
            DataOutcome.Failure(DataError.Local(error))
          }
      return when (outcome) {
        is DataOutcome.Failure -> outcome
        is DataOutcome.Success -> {
          val session = DatasetSession(dataset, access, epoch, scope, jobs)
          active.value = ActiveDataset.Open(session)
          opened = true
          session.onOpen()
          DataOutcome.Success(session)
        }
      }
    } finally {
      if (!opened) {
        jobs.cancel()
        withContext(NonCancellable + ioDispatcher) { scope.close() }
      }
    }
  }
}

private suspend fun OpenPolicy.refusing(
    dataset: Dataset,
    access: DatasetAccess,
): DataOutcome.Failure? =
    invalidAccess(dataset, access) ?: refusal(dataset)?.let { DataOutcome.Failure(it) }

// The guest has no account to be signed out of; it is `Linked` by convention.
private fun invalidAccess(dataset: Dataset, access: DatasetAccess): DataOutcome.Failure? =
    if (dataset is Dataset.Guest && access == DatasetAccess.SignedOut) {
      DataOutcome.Failure(DataError.InvalidInput("The guest dataset cannot be opened signed out"))
    } else {
      null
    }
