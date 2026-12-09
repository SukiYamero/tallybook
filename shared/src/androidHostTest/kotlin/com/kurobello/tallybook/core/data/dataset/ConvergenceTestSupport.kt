package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.cuentaAggregate
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.isSystemCategoria
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers

/** The three datasets of the races: the order of the IDs is what decides the winner. */
internal val LOWER_ID: DatasetId = DatasetId.parse("0a1b2c3d-4e5f")!!
internal val MIDDLE_ID: DatasetId = DatasetId.parse("5e5e5e5e-0001")!!
internal val HIGHER_ID: DatasetId = DatasetId.parse("f0f0f0f0-0002")!!

internal fun googleOf(id: DatasetId) = Dataset.Google(id, TEST_GOOGLE_ACCOUNT.subject)

/** Every new dataset of the device gets [id], which is how a test fixes which one is lower. */
internal fun fixedId(id: DatasetId) = DatasetIdFactory { id }

private val PUBLISHED_AT = Instant.fromEpochMilliseconds(1_800_000_000_000)

/** The device's dataset as the race left it: the guest rows moved into a new, ready dataset. */
internal suspend fun JoinTestBed.associate(rows: List<SyncAggregate>): Dataset.Google {
  guest(rows)
  checkNotNull(association.move().await()) { "The association move failed" }
  return checkNotNull(record).dataset
}

private fun JoinTestBed.stateOfSession(): Pair<SyncStateStore, SyncLocalStore> {
  val database = sessionDatabase()
  val state = SyncStateStore(database, Dispatchers.Unconfined)
  return state to SyncLocalStore(database, state, Dispatchers.Unconfined, OWN_NODE)
}

/** Uploads the open dataset's whole content as its first base and has it acknowledged. */
internal suspend fun JoinTestBed.publishBase(fileId: String): List<SyncAggregate> {
  val dataset = checkNotNull(record).dataset
  val (state, local) = stateOfSession()
  val captured = (local.captureBase() as DataOutcome.Success).data
  ForeignWriter(remote, SyncCodec(), dataset.id, dataset.subject, OWN_NODE)
      .base(fileId, captured.aggregates)
  state.stage(
      StagedFile(fileId, SyncFileKind.Base, Digests("sha", "md5", 10)),
      captured.outboxKeys,
      StagedPlan.Empty,
  )
  state.acknowledgeStaged(PUBLISHED_AT)
  return captured.aggregates
}

/**
 * A change file of the open dataset written by another installation of it and applied by this
 * device: its rows are in the database, which no longer waits to publish them.
 */
internal suspend fun JoinTestBed.receiveChange(
    fileId: String,
    node: String,
    vararg rows: SyncAggregate,
) {
  val dataset = checkNotNull(record).dataset
  val database = sessionDatabase()
  rows.forEach {
    database.upsertAggregateRaw(it)
    database.syncQueries.deleteOutboxKey(it.key.table, it.key.id)
  }
  ForeignWriter(remote, SyncCodec(), dataset.id, dataset.subject, node).change(fileId, *rows)
  val state = SyncStateStore(database, Dispatchers.Unconfined)
  database.transaction {
    with(state) { this@transaction.recordApplied(mapOf(fileId to SyncFileKind.Change)) }
  }
}

/** What the winner's device left on Drive: a base and a change. */
internal const val WINNER_BASE = "base-winner"
internal const val WINNER_CHANGE = "change-winner"

internal fun winnerRows(): List<SyncAggregate> =
    listOf(
        movimientoAggregate("mov-winner", foreignStamp(10)),
        movimientoAggregate("mov-both", foreignStamp(20), descripcion = "winner"),
        movimientoAggregate("mov-winner-wins", foreignStamp(60), descripcion = "winner"),
        cuentaAggregate("cue-winner", foreignStamp(11)),
    )

/** The same keys the winner holds, edited later on the loser's side or earlier. */
internal fun loserRows(): List<SyncAggregate> =
    GUEST_SEED_ROWS +
        GUEST_USER_ROWS +
        listOf(
            movimientoAggregate("mov-both", ownStamp(25), descripcion = "loser"),
            movimientoAggregate("mov-winner-wins", ownStamp(3), descripcion = "loser"),
        )

/** Another device of the winner's dataset wrote its first base and one change. */
internal fun ForeignWriter.winnerDataset(
    changeRows: List<SyncAggregate> = listOf(movimientoAggregate("mov-change", foreignStamp(30)))
) {
  base(WINNER_BASE, winnerRows())
  change(WINNER_CHANGE, *changeRows.toTypedArray())
}

internal fun winnerWriter(remote: AuditedRemote, id: DatasetId = LOWER_ID) =
    ForeignWriter(remote, SyncCodec(), id, TEST_GOOGLE_ACCOUNT.subject, FOREIGN_NODE)

/** Every row a dataset moves when it is merged into another: all but the `SEED` categorías. */
internal fun List<SyncAggregate>.movable(): List<SyncAggregate> = filterNot {
  it.stamp == ChangeStamp.SEED && it.root.isSystemCategoria()
}

/** The listing the fake Drive shows now, as the analysis reads it. */
internal fun AuditedRemote.listedFiles(): List<SyncFile> =
    stored.filterKeys { it !in unlisted }.map { (id, file) -> describe(id, file) }

/** A ledger that survives [JoinTestBed.restart], as the device's does. */
internal class InMemoryOrphanLedger : OrphanReportLedger {
  private val reported = mutableSetOf<Pair<DatasetId, OrphanKeepReason>>()

  override suspend fun shouldReport(id: DatasetId, reason: OrphanKeepReason) =
      (id to reason) !in reported

  override suspend fun markReported(id: DatasetId, reason: OrphanKeepReason) {
    reported += id to reason
  }

  override suspend fun forget(entries: Set<Pair<DatasetId, OrphanKeepReason>>) {
    reported -= entries
  }

  override suspend fun entries(): Set<Pair<DatasetId, OrphanKeepReason>> = reported.toSet()
}
