package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.TransactionWithoutReturn
import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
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
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild
import com.kurobello.tallybook.core.model.sync.SyncFileKind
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
private const val MAX_NODE = "ffffffffffffffff"

/**
 * The rows stamped after a millisecond limit, from one snapshot. A row is [unpublished] when its
 * key is in the outbox and its stamp is not the staged one, whatever node stamped it (a guest row
 * that an Auto Backup restore left with an old node is as unpublished as an own one), or when it
 * carries this node, is not staged at that stamp and the dataset has no base (association empties
 * the outbox without publishing). Every other row this node stamped is [published]: a copy of it
 * may have left the device. [floor] is the highest stamp of every row outside [unpublished] (a row
 * of another installation outside the outbox came from Drive), or `null` for an empty dataset.
 */
private data class FutureStampScan(
    val unpublished: Map<AggregateKey, ChangeStamp>,
    val published: Map<AggregateKey, ChangeStamp>,
    val floor: ChangeStamp?,
)

/** Raised inside the restamp transaction, so a published row is never rewritten. */
class FutureStampViolation(val keys: Set<AggregateKey>) :
    IllegalStateException(
        "Rows stamped ahead of Google's time were already published: ${keys.size}"
    )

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
 * - [captureChanges]: only `SEED` writes and keys whose row vanished are dropped; every other key
 *   is a local unpublished write and stays until its file is acknowledged.
 * - [restampForSync]: additionally one key per restamped row, which carries the clock's node.
 * - [mergeIn]: additionally one key per aggregate the merge wrote, whatever its node; they are
 *   published. Callers that merge files use [apply], which drops the keys of what it wrote.
 * - [apply]: the merge's own keys are dropped again in the same transaction, so only the local
 *   unpublished writes (and the repairs') remain.
 * - [replaceWith]: empty, because every key the upserts enqueued is cleared in the same
 *   transaction.
 *
 * Callers prepare the [ChangeClock] after [mergeIn] and [replaceWith], which can raise the stored
 * maximum stamp.
 */
// One transactional entry point per way a dataset's rows move; splitting would scatter the outbox
// rules each of them keeps.
@Suppress("TooManyFunctions")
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
   * The current aggregates of every outbox key whose row exists and is not `SEED`, whoever stamped
   * it, or `null` when there are none. Only `SEED` writes and keys whose row vanished leave the
   * outbox here. There is no node filter: [apply] already removed the keys a merge wrote, so every
   * other key is a local unpublished write, including rows merged in from guest data that an Auto
   * Backup restore stamped with an old installation.
   */
  suspend fun captureChanges(): DataOutcome<CapturedContent?> = inTransaction {
    val keys = stateStore.outboxKeys()
    val loaded = loadAggregates(keys).associateBy { it.key }
    val (publishable, dropped) =
        keys.partition { key -> loaded[key]?.let { it.stamp != ChangeStamp.SEED } == true }
    with(stateStore) { dropFromOutbox(dropped) }
    if (publishable.isEmpty()) {
      null
    } else {
      val aggregates = publishable.map { loaded.getValue(it) }
      CapturedContent(aggregates, aggregates.associate { it.key to it.stamp })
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
   * Gives the unpublished rows stamped after [limitMillis] a fresh stamp from [clock], one per row,
   * in ascending order of their old stamps so their relative order is kept; a tombstone moves
   * `updated_at` and `deleted_at` together. Returns how many rows it restamped.
   *
   * Runs in two steps: a read of those rows, then [resetClock] with the highest stamp of every row
   * that stays (suspending, so it cannot run inside a transaction), then one write transaction that
   * rereads the rows and restamps them. Nothing is reset when no row is ahead, and a failure in
   * between leaves the rows as they were for the next run. When that highest stamp (a received row
   * ahead of the limit) is itself above [limitMillis], it returns 0 and changes nothing: the
   * publisher holds the rows back until Google's time passes it, and a later run restamps them.
   *
   * Unpublished rows are the outbox rows whose stamp is not staged, whatever node stamped them (a
   * merged-in guest row ahead of Google's time is restamped like an own one), and, while the
   * dataset has no base (`SyncState.hasBase`), every other row this node stamped. A row this node
   * stamped that is staged for upload, or, once the dataset has a base, is outside the outbox, may
   * already have left the device: finding one fails with a [FutureStampViolation] and nothing is
   * reset or rewritten (the write transaction checks again, for a row published meanwhile). A row
   * of another installation outside the outbox came from Drive and only raises the floor. Rows
   * still `SEED` are never touched. [clock] must be prepared.
   */
  suspend fun restampFutureStamps(
      clock: ChangeClock,
      limitMillis: Long,
      resetClock: suspend (floor: ChangeStamp?) -> Unit,
  ): DataOutcome<Int> {
    val owner =
        when (val outcome = node()) {
          is DataOutcome.Success -> outcome.data
          is DataOutcome.Failure -> return outcome
        }
    return inTransaction { futureStamps(database, stateStore, owner, limitMillis) }
        .andThen { scan ->
          when {
            scan.published.isNotEmpty() ->
                DataOutcome.Failure(DataError.Local(FutureStampViolation(scan.published.keys)))
            scan.unpublished.isEmpty() -> DataOutcome.Success(0)
            // A restamp lands above the floor, so it would be above the limit again and the next
            // run would rewrite the same rows; the publisher holds them back until the time passes.
            scan.floor.isAheadOf(limitMillis) -> DataOutcome.Success(0)
            else -> {
              resetClock(scan.floor)
              inTransaction { database.restampAhead(stateStore, clock, owner, limitMillis) }
            }
          }
        }
  }

  /**
   * Merges [aggregates] into the dataset: per key the higher root stamp wins whole (root and child
   * set), equal stamps are the same write, a `SEED` aggregate only fills an absent key, and a
   * system categoría keeps the local `nombre`, which each device localizes.
   *
   * The keys it enqueues stay in the outbox and are published, whichever node stamped the rows: use
   * it for data that is not yet on Drive (guest rows, a former dataset). Callers that merge files
   * received from Drive use [apply], which drops the keys of what it wrote.
   */
  suspend fun mergeIn(aggregates: Sequence<SyncAggregate>): DataOutcome<Unit> = inTransaction {
    aggregates.chunked(MERGE_CHUNK).forEach { mergeChunk(it) }
  }

  /**
   * One write transaction for a batch of received files, all or nothing, so screens observe one
   * change after the commit:
   * 1. [ChangeClock.observe] the highest incoming stamp against [ApplyBatch.bound], so every later
   *    local write is above what was merged; a stamp beyond it throws [ReceiveBoundViolation] (the
   *    clock only moves forward, so it may stay advanced);
   * 2. merge every file, bases first and then by file ID, collecting the keys the merge wrote;
   * 3. drop the merge's keys from the outbox: a written row now equals an aggregate Drive holds,
   *    whichever node stamped it (this device's own earlier files read again after a rejoin
   *    included). A local unpublished edit that wins is not written and keeps its key; one that
   *    loses is overwritten and its key dropped, so nothing stale is published;
   * 4. run [repairs] when not `null`, only for the last batch of an apply step: a repair that sees
   *    half of the files could tombstone the wrong budget or revive a row a later file would have
   *    kept deleted. Its writes enqueue their keys (after the drop, so they stay) and are published
   *    by the next capture; a repair's rewrite carries a newer stamp, so it beats an older
   *    concurrent edit of the same row by design;
   * 5. record the files, the covered IDs and every received base's manifest as applied.
   *
   * A batch that was already applied writes nothing.
   */
  suspend fun apply(
      batch: ApplyBatch,
      clock: ChangeClock,
      repairs: ((TallybookDatabase, ChangeClock) -> Int)?,
  ): DataOutcome<ApplyCommit> = inTransaction {
    val files = batch.files.sortedWith(compareBy({ it.kind != SyncFileKind.Base }, { it.fileId }))
    files
        .mapNotNull { StampBound.maxStamp(it.envelope.aggregates) }
        .maxOrNull()
        ?.let { if (!clock.observe(it, batch.bound)) throw ReceiveBoundViolation() }
    val written = mutableSetOf<AggregateKey>()
    files.forEach { file ->
      file.envelope.aggregates.chunked(MERGE_CHUNK).forEach { written += mergeChunk(it) }
    }
    with(stateStore) { dropFromOutbox(written) }
    val repaired = repairs?.invoke(database, clock) ?: 0
    with(stateStore) {
      recordApplied(batch.covered + files.associate { it.fileId to it.kind })
      files.forEach { file ->
        file.envelope.base?.let { recordBaseManifest(file.fileId, it.manifest) }
      }
    }
    ApplyCommit(written.size, repaired)
  }

  /**
   * Runs [repairs] in a transaction of their own, for the callers that merge outside [apply] (a
   * join, a convergence, the merge of guest data), so a duplicate budget or a tombstoned cuenta
   * that arrives with those rows is repaired before the dataset opens. Returns how many rows the
   * repairs wrote. [clock] must be prepared above the merged rows.
   */
  suspend fun runRepairs(
      clock: ChangeClock,
      repairs: (TallybookDatabase, ChangeClock) -> Int,
  ): DataOutcome<Int> = inTransaction { repairs(database, clock) }

  /**
   * Replaces the whole dataset with [aggregates]. All or nothing: a failure, including one thrown
   * while the sequence is read, leaves the database as it was.
   */
  suspend fun replaceWith(aggregates: Sequence<SyncAggregate>): DataOutcome<Unit> = inTransaction {
    SyncTables.all.forEach { database.deleteAllRaw(it) }
    aggregates.forEach { database.upsertAggregateRaw(it) }
    with(stateStore) { clearOutbox() }
  }

  /**
   * "Use Drive's copy", all or nothing: replaces every synced row with [WholeCopyReplacement], then
   * records what the next cycle must believe in the same transaction (the applied set and the base
   * manifests become exactly the folded files and the files their manifests cover, whatever was
   * applied before is forgotten; the declined files, the current bases, no outbox, no pause). It
   * checks first that the rows are still the ones the protected copy holds
   * ([LocalChangedSinceProtection]) and afterwards that they equal the fold, so a row written in
   * between is never lost unprotected and a bad write never commits. Callers prepare the
   * [ChangeClock] afterwards: the stored maximum stamp may have risen.
   */
  suspend fun replaceWithDriveCopy(copy: WholeCopyReplacement): DataOutcome<Unit> = inTransaction {
    if (CanonicalContent.hash(database.selectAllAggregates().asSequence()) != copy.protectedHash) {
      throw LocalChangedSinceProtection()
    }
    SyncTables.all.forEach { database.deleteAllRaw(it) }
    copy.aggregates.forEach { database.upsertAggregateRaw(it) }
    check(
        CanonicalContent.hash(database.selectAllAggregates().asSequence()) ==
            CanonicalContent.hash(copy.aggregates.asSequence())
    ) {
      "The replaced rows do not equal the folded copy"
    }
    with(stateStore) {
      clearOutbox()
      this@inTransaction.decline(copy.declined)
      this@inTransaction.replaceApplied(copy.applied, copy.manifests)
      this@inTransaction.recordListing(copy.currentBases)
      this@inTransaction.clearPause()
    }
  }

  /** Writes what wins in [chunk] and returns the keys it wrote. */
  private fun mergeChunk(chunk: List<SyncAggregate>): Set<AggregateKey> {
    val local = loadAggregates(chunk.map { it.key }.distinct()).associateBy { it.key }
    val merged = SyncMerge.merge(local, chunk.asSequence())
    merged.changed.sorted().forEach { database.upsertAggregateRaw(merged.aggregates.getValue(it)) }
    return merged.changed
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

private fun futureStamps(
    database: TallybookDatabase,
    stateStore: SyncStateStore,
    owner: String,
    limitMillis: Long,
): FutureStampScan {
  val bound = ChangeStamp.of(limitMillis, ChangeStamp.MAX_COUNTER, MAX_NODE).value
  val outbox = stateStore.outboxKeys().toSet()
  val staged = stateStore.stagedKeys()
  val hasBase = stateStore.current()?.hasBase == true
  val ahead =
      database.changeStampQueries.selectStampsAbove(bound).executeAsList().map {
        AggregateKey(it.table_name, it.row_id) to ChangeStamp.parse(it.stamp)
      }
  val (unpublished, others) =
      ahead.partition { (key, stamp) ->
        staged[key] != stamp && (key in outbox || (!hasBase && stamp.isFrom(owner)))
      }
  val (published, received) = others.partition { (_, stamp) -> stamp.isFrom(owner) }
  val below = database.changeStampQueries.selectMaxStampAtOrBelow(bound).executeAsOne().max_stamp
  return FutureStampScan(
      unpublished = unpublished.toMap(),
      published = published.toMap(),
      floor =
          (listOfNotNull(below?.let(ChangeStamp::parse)) + received.map { it.second }).maxOrNull(),
  )
}

private fun TallybookDatabase.restampAhead(
    stateStore: SyncStateStore,
    clock: ChangeClock,
    owner: String,
    limitMillis: Long,
): Int {
  val scan = futureStamps(this, stateStore, owner, limitMillis)
  if (scan.published.isNotEmpty()) throw FutureStampViolation(scan.published.keys)
  return scan.unpublished.keys
      .groupBy({ it.table }, { it.id })
      .flatMap { (tableName, ids) ->
        val table = checkNotNull(SyncTables.byName(tableName)) { "Unknown table $tableName" }
        ids.chunked(LOOKUP_CHUNK).flatMap { selectRawByIds(table, it).filterIsInstance<SyncRoot>() }
      }
      .sortedWith(compareBy({ it.updatedAt }, { it.key }))
      .onEach { upsertRaw(it.restamped(clock.next())) }
      .size
}

private fun ChangeStamp?.isAheadOf(limitMillis: Long): Boolean =
    this != null && epochMillis > limitMillis

private fun ChangeStamp.isFrom(node: String): Boolean =
    this != ChangeStamp.SEED && value.takeLast(NODE_LENGTH) == node

internal fun SyncRoot.isSystemCategoria(): Boolean =
    this is CategoriaRow && origen == CategoriaOrigen.SISTEMA.storageKey

/**
 * Every aggregate of this database except the `SEED` system categorías, ordered by key, from one
 * snapshot: what moves with the person's data when a dataset is associated. Unlike
 * [SyncLocalStore.captureBase] it keeps the other `SEED` rows (the default cash cuenta, the seeded
 * preference, migration 6 user rows), which [SyncLocalStore.restampForSync] stamps once they sit in
 * the destination; dropping them would lose the rows that movimientos point at.
 */
internal suspend fun TallybookDatabase.captureForAssociation(
    dispatcher: CoroutineDispatcher,
    failures: DataFailureReporter = DataFailureReporter.None,
): DataOutcome<List<SyncAggregate>> =
    runLocalDataOperation(dispatcher, failures, DataOperation.DATASET_ASSOCIATION_CAPTURE) {
      selectAllAggregates().filterNot {
        it.stamp == ChangeStamp.SEED && it.root.isSystemCategoria()
      }
    }

/** The aggregate [restampForSync] leaves behind for a row that held `SEED`, given its new stamp. */
internal fun SyncAggregate.restamped(stamp: ChangeStamp): SyncAggregate =
    SyncAggregate(key, root.restamped(stamp), children)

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
