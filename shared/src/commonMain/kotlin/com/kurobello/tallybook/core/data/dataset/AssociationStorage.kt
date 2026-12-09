package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.maxStoredChangeStamp
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.captureForAssociation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One dataset's database with the sync stores the association reads and writes it through. */
internal class AssociationDb(
    val database: TallybookDatabase,
    val state: SyncStateStore,
    val local: SyncLocalStore,
)

/**
 * Database access for the association. A dataset that is not open is opened through a driver that
 * lives only for one block, so a second long-lived connection never holds a file next to a session.
 */
internal class AssociationStorage(
    private val datasets: ActiveDatasetController,
    private val driverFactory: DatabaseDriverFactory,
    private val installation: InstallationIdRepository,
    val dispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) {
  /**
   * Opens [dataset]'s file privately; it is created when it does not exist, so the guest goes
   * through [withGuest] instead.
   */
  suspend fun <T> withDatabase(dataset: Dataset, block: suspend (AssociationDb) -> T): T {
    val driver = withContext(dispatcher) { driverFactory.createDriver(dataset) }
    try {
      return block(of(TallybookDatabase(driver)))
    } finally {
      withContext(NonCancellable + dispatcher) { driver.close() }
    }
  }

  /**
   * The open guest session's database when there is one, else a private one. The guest file is
   * never created here: once it was erased, [ifMissing] stands in for it, because an empty file
   * without a bootstrapped schema is not a guest dataset.
   */
  suspend fun <T> withGuest(ifMissing: () -> T, block: suspend (AssociationDb) -> T): T {
    val guest =
        (datasets.active.value as? ActiveDataset.Open)?.session?.takeIf {
          it.dataset == Dataset.Guest
        }
    return when {
      guest != null -> block(of(guest.scope.get<TallybookDatabase>()))
      !driverFactory.exists(Dataset.Guest) -> ifMissing()
      else -> withDatabase(Dataset.Guest, block)
    }
  }

  /** What the guest holds, as [capture] reads it; nothing when the guest file does not exist. */
  suspend fun captureGuest(): DataOutcome<List<SyncAggregate>> =
      withGuest(ifMissing = { DataOutcome.Success(emptyList()) }) { capture(it) }

  fun of(database: TallybookDatabase): AssociationDb {
    val state = SyncStateStore(database, dispatcher)
    return AssociationDb(
        database,
        state,
        SyncLocalStore(database, state, dispatcher, installation::nodeId),
    )
  }

  /** Every row that moves with the guest data, ordered by key. */
  suspend fun capture(db: AssociationDb): DataOutcome<List<SyncAggregate>> =
      db.database.captureForAssociation(dispatcher, failures)

  fun exists(dataset: Dataset): Boolean = driverFactory.exists(dataset)

  fun googleDatasetIds(): List<DatasetId> = driverFactory.googleDatasetIds()

  /** The caller has closed every driver of [dataset]. */
  suspend fun delete(dataset: Dataset) {
    withContext(NonCancellable + dispatcher) { driverFactory.deleteDatabase(dataset) }
  }

  /** Prepares [clock] above everything [db] stores, as rows written by it must be. */
  suspend fun prepare(clock: ChangeClock, db: AssociationDb): DataOutcome<Unit> = clock.prepare {
    db.database.maxStoredChangeStamp(dispatcher)
  }
}

internal fun <T> DataOutcome<T>.orThrow(): T = fold(onSuccess = { it }, onFailure = { throw it })

/** The `sync_state` of [dataset]'s file; `null` when it has none or cannot be read. */
@Suppress("TooGenericExceptionCaught")
internal suspend fun AssociationStorage.readSyncState(dataset: Dataset.Google): SyncState? =
    try {
      withDatabase(dataset) { it.state.readTransaction { current() } }
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      null
    }
