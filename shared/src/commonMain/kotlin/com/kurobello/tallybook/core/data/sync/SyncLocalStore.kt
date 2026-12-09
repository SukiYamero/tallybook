package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.TransactionWithoutReturn
import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CapturedContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CorreccionFraseRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.LocalHash
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild
import com.kurobello.tallybook.core.model.sync.SyncMerge
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncTables
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

private const val NODE_LENGTH = 16
private const val LOOKUP_CHUNK = 400
private const val MERGE_CHUNK = 200

/**
 * Reads coherent sets of one dataset's aggregates for publication and verification, and prepares
 * its rows for sync. It needs only a database and the dataset's [SyncStateStore], so the
 * association can use it on a privately opened one.
 *
 * Every method is one transaction and a failure comes back as [DataError.Local]. A capture reads
 * the rows and the outbox from one snapshot, so a write committed meanwhile is wholly in or wholly
 * out. The outbox is filled by triggers on every insert and every stamp change of a synced root, so
 * after each operation it holds:
 * - [captureBase], [localHash]: unchanged.
 * - [captureChanges]: only keys whose row carries this node's stamp; the others are dropped.
 * - [restampForSync]: additionally one key per restamped row, which carries the clock's node.
 * - [mergeIn]: additionally one key per aggregate the merge wrote, whatever its node, so the next
 *   [captureChanges] drops the ones a foreign stamp won.
 * - [replaceWith]: empty, because every key the upserts enqueued is cleared in the same
 *   transaction.
 *
 * Callers prepare the [ChangeClock] after [mergeIn] and [replaceWith], which can raise the stored
 * maximum stamp.
 */
class SyncLocalStore(
    private val database: TallybookDatabase,
    private val stateStore: SyncStateStore,
    private val dispatcher: CoroutineDispatcher,
    private val node: suspend () -> DataOutcome<String>,
) {

  constructor(
      database: TallybookDatabase,
      stateStore: SyncStateStore,
      dispatcher: CoroutineDispatcher,
      node: String,
  ) : this(database, stateStore, dispatcher, { DataOutcome.Success(node) })

  /**
   * Every non-`SEED` aggregate, ordered by key, with the outbox keys and the stamps of their rows.
   */
  suspend fun captureBase(): DataOutcome<CapturedContent> = inTransaction {
    val all = database.selectAllAggregates()
    val stamps = all.associate { it.key to it.stamp }
    CapturedContent(
        aggregates = all.filter { it.stamp != ChangeStamp.SEED },
        outboxKeys =
            stateStore.outboxKeys().mapNotNull { key -> stamps[key]?.let { key to it } }.toMap(),
    )
  }

  /**
   * The current aggregates of the outbox keys whose row carries this node's stamp, or `null` when
   * there are none. Every other key (a merged foreign row, a `SEED` write, a vanished row) leaves
   * the outbox here, so the outbox can empty.
   */
  suspend fun captureChanges(): DataOutcome<CapturedContent?> {
    val owner =
        when (val outcome = node()) {
          is DataOutcome.Success -> outcome.data
          is DataOutcome.Failure -> return outcome
        }
    return inTransaction {
      val keys = stateStore.outboxKeys()
      val loaded = loadAggregates(keys).associateBy { it.key }
      val (own, dropped) = keys.partition { key -> loaded[key]?.stamp?.isFrom(owner) == true }
      with(stateStore) { dropFromOutbox(dropped) }
      if (own.isEmpty()) {
        null
      } else {
        val aggregates = own.map { loaded.getValue(it) }
        CapturedContent(aggregates, aggregates.associate { it.key to it.stamp })
      }
    }
  }

  /** The canonical hash of the non-`SEED` content and the outbox size, from one snapshot. */
  suspend fun localHash(): DataOutcome<LocalHash> = inTransaction {
    LocalHash(
        hash = CanonicalContent.hash(database.selectAllAggregates().asSequence()),
        outboxSize = stateStore.outboxSize(),
    )
  }

  /**
   * Gives every row stamped `SEED` that is not a system categoría (default cash cuentas, the seeded
   * `dataset_preference`, migration 6 user rows) a fresh stamp from [clock], one per row, in one
   * transaction; system categorías keep `SEED`. Returns how many rows it restamped. [clock] must
   * already be prepared above this dataset's stored maximum.
   */
  suspend fun restampForSync(clock: ChangeClock): DataOutcome<Int> = inTransaction {
    SyncTables.roots.sumOf { table ->
      val stale =
          database.selectAllRaw(table).filterIsInstance<SyncRoot>().filter {
            it.updatedAt == ChangeStamp.SEED.value && !it.isSystemCategoria()
          }
      stale.forEach { database.upsertRaw(it.restamped(clock.next())) }
      stale.size
    }
  }

  /**
   * Merges [aggregates] into the dataset: per key the higher root stamp wins whole (root and child
   * set), equal stamps are the same write, a `SEED` aggregate only fills an absent key, and a
   * system categoría keeps the local `nombre`, which each device localizes.
   */
  suspend fun mergeIn(aggregates: Sequence<SyncAggregate>): DataOutcome<Unit> = inTransaction {
    aggregates.chunked(MERGE_CHUNK).forEach { mergeChunk(it) }
  }

  /**
   * Replaces the whole dataset with [aggregates]. All or nothing: a failure, including one thrown
   * while the sequence is read, leaves the database as it was.
   */
  suspend fun replaceWith(aggregates: Sequence<SyncAggregate>): DataOutcome<Unit> = inTransaction {
    SyncTables.all.forEach { database.deleteAllRaw(it) }
    aggregates.forEach { database.upsertAggregateRaw(it) }
    with(stateStore) { clearOutbox() }
  }

  private fun mergeChunk(chunk: List<SyncAggregate>) {
    val local = loadAggregates(chunk.map { it.key }.distinct()).associateBy { it.key }
    val merged = SyncMerge.merge(local, chunk.asSequence())
    merged.changed.sorted().forEach { database.upsertAggregateRaw(merged.aggregates.getValue(it)) }
  }

  /** The stored aggregates of [keys], in key order; a key without a row yields nothing. */
  private fun loadAggregates(keys: Collection<AggregateKey>): List<SyncAggregate> =
      keys
          .groupBy({ it.table }, { it.id })
          .flatMap { (tableName, ids) ->
            val table = checkNotNull(SyncTables.byName(tableName)) { "Unknown table $tableName" }
            val childTables = SyncTables.children.filter { it.parent == table }
            ids.distinct().chunked(LOOKUP_CHUNK).flatMap { chunk ->
              val roots = database.selectRawByIds(table, chunk).filterIsInstance<SyncRoot>()
              val children =
                  childTables
                      .flatMap { database.selectRawByIds(it, chunk) }
                      .filterIsInstance<SyncChild>()
              groupAggregates(roots, children)
            }
          }
          .sortedBy { it.key }

  // The lambda is a SQLDelight transaction body, which returns Unit: the result travels out in a
  // list, as SyncStateStore does. A broad catch is the repository boundary, as in
  // runLocalDataOperation.
  @Suppress("TooGenericExceptionCaught")
  private suspend fun <T> inTransaction(block: TransactionWithoutReturn.() -> T): DataOutcome<T> =
      withContext(dispatcher) {
        try {
          val result = mutableListOf<T>()
          database.transaction { result += block() }
          DataOutcome.Success(result.single())
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          DataOutcome.Failure(DataError.Local(error))
        }
      }
}

private fun ChangeStamp.isFrom(node: String): Boolean =
    this != ChangeStamp.SEED && value.takeLast(NODE_LENGTH) == node

private fun SyncRoot.isSystemCategoria(): Boolean =
    this is CategoriaRow && origen == CategoriaOrigen.SISTEMA.storageKey

// A tombstone carries its own stamp as `deleted_at`, so a restamped tombstone moves both.
private fun SyncRoot.restamped(stamp: ChangeStamp): SyncRoot {
  val value = stamp.value
  val deleted = deletedAt?.let { value }
  return when (this) {
    is MovimientoRow -> copy(updatedAt = value, deletedAt = deleted)
    is CategoriaRow -> copy(updatedAt = value, deletedAt = deleted)
    is EtiquetaRow -> copy(updatedAt = value, deletedAt = deleted)
    is CuentaRow -> copy(updatedAt = value, deletedAt = deleted)
    is TransferenciaRow -> copy(updatedAt = value, deletedAt = deleted)
    is RecurrenciaRow -> copy(updatedAt = value, deletedAt = deleted)
    is PresupuestoRow -> copy(updatedAt = value, deletedAt = deleted)
    is CorreccionFraseRow -> copy(updatedAt = value, deletedAt = deleted)
    is DatasetPreferenceRow -> copy(updatedAt = value)
  }
}
