package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.WallClock
import com.kurobello.tallybook.core.data.sync.cuentaAggregate
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import java.io.File
import java.nio.file.Files
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/** The dataset the fake Drive holds, owned by the linked account. */
internal val DRIVE_DATASET = TEST_GOOGLE_DATASET

private object JoinNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

internal fun presupuestoAggregate(
    id: String,
    stamp: String,
    categoriaId: String = "cat-budget",
    deleted: String? = null,
): SyncAggregate =
    SyncAggregate.of(
        PresupuestoRow(
            id = id,
            categoriaId = categoriaId,
            moneda = "COP",
            montoMinor = 50_000,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = deleted,
        )
    )

internal fun movimientoOn(id: String, stamp: String, cuentaId: String): SyncAggregate {
  val row = movimientoAggregate(id, stamp).root as MovimientoRow
  return SyncAggregate.of(row.copy(cuentaId = cuentaId))
}

internal fun preferenceAggregate(moneda: String, stamp: String): SyncAggregate =
    SyncAggregate.of(DatasetPreferenceRow(id = 1, monedaPrincipal = moneda, updatedAt = stamp))

internal fun deletedCuentaAggregate(id: String, stamp: String): SyncAggregate {
  val live = cuentaAggregate(id, stamp).root as CuentaRow
  return SyncAggregate.of(live.copy(updatedAt = stamp, deletedAt = stamp))
}

/** What the account's other device left on Drive: a base and a change it does not cover. */
internal const val DRIVE_BASE = "base-drive"
internal const val DRIVE_CHANGE = "change-drive"

internal fun ForeignWriter.standardDataset(
    extra: List<SyncAggregate> = emptyList(),
    changeRows: List<SyncAggregate> = listOf(movimientoAggregate("mov-change", foreignStamp(30))),
) {
  base(
      DRIVE_BASE,
      listOf(
          movimientoAggregate("mov-drive", foreignStamp(10)),
          movimientoAggregate("mov-both", foreignStamp(20), descripcion = "drive"),
          cuentaAggregate("cue-drive", foreignStamp(11)),
          preferenceAggregate("USD", foreignStamp(5)),
      ) + extra,
  )
  change(DRIVE_CHANGE, *changeRows.toTypedArray())
}

/**
 * One device of a join test: a real association over file-backed drivers and a fake Drive, which
 * [restart] rebuilds over the same files and Drive as a process restart would.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class JoinTestBed(
    private val test: TestScope,
    val directory: File,
    record: RetainedRecord? = null,
    val remote: AuditedRemote = AuditedRemote(),
    codec: SyncCodec = SyncCodec(),
    private val ids: DatasetIdFactory = DatasetIdFactory.Random,
    private val ledger: OrphanReportLedger = NoOrphanLedger,
    private val erasedElsewhere: ErasedElsewhereSink = ErasedElsewhereSink.None,
    private val stuckJoins: UpdateRequiredLedger = UpdateRequiredLedger.None,
) {
  val clock = HybridChangeClock(WallClock(), JoinNode)
  val fixture = TransitionsFixture(test, directory, requireGoogleFile = true)
  val failures = RecordingDataFailures()
  val orphanReports = RecordingOrphanReporter()
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  private val storage =
      AssociationStorage(fixture.controller, fixture.factory, JoinNode, dispatcher)
  val eraser = GuestEraser(fixture.retained, fixture.controller, storage, failures)
  private val recovery =
      DatasetRecovery(
          fixture.retained,
          storage,
          eraser,
          ledger,
          orphanReports,
          fixture.links,
          failures,
      )
  val transitions = fixture.transitions(test.backgroundScope, recovery)
  val harness =
      AssociationHarness(
          fixture,
          transitions,
          test,
          codec,
          changeClock = clock,
          failures = failures,
          remote = remote,
          ids = ids,
          erasedElsewhere = erasedElsewhere,
          stuckJoins = stuckJoins,
      )
  val drive = ForeignWriter(remote, codec, DRIVE_DATASET.id, DRIVE_DATASET.subject, FOREIGN_NODE)

  init {
    fixture.retained.set(record)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val guestSource =
        DatabaseGuestUserDataSource(fixture.controller, fixture.factory, dispatcher, failures)
    fixture.guestHasUserData = { guestSource.hasUserData() }
  }

  val record: RetainedRecord?
    get() = fixture.retained.only

  val association: DatasetAssociation
    get() = harness.association

  val convergence: DatasetConvergence
    get() = harness.convergence

  val reachedSteps: List<Int>
    get() = harness.reached.filterIsInstance<SyncCheckpoint.AssociationStep>().map { it.step }

  /** Opens the guest, as the app does before offering the join, and seeds it with [rows]. */
  suspend fun guest(rows: List<SyncAggregate>): List<SyncAggregate> {
    fixture.controller.open(Dataset.Guest)
    harness.seedGuest(rows)
    return harness.guestRows()
  }

  /** The open dataset's database, the one its coordinator would publish from. */
  fun sessionDatabase(): TallybookDatabase =
      (fixture.controller.active.value as ActiveDataset.Open).session.scope.get()

  /**
   * What the first cycle of the open dataset does: publishes every outbox key as one change file
   * and has it acknowledged. Returns the aggregates the file carried.
   */
  suspend fun publishPending(): List<SyncAggregate> {
    val database = sessionDatabase()
    val state = SyncStateStore(database, Dispatchers.Unconfined)
    val local = SyncLocalStore(database, state, Dispatchers.Unconfined, OWN_NODE)
    val captured = checkNotNull((local.captureChanges() as DataOutcome.Success).data)
    state.stage(
        StagedFile("change-own", SyncFileKind.Change, Digests("sha", "md5", 10)),
        captured.outboxKeys,
        plan = null,
    )
    state.acknowledgeStaged(Instant.fromEpochMilliseconds(1_800_000_000_000))
    return captured.aggregates
  }

  /** The app after a restart: every store, driver and controller built anew over the same files. */
  fun restart(
      files: File = directory,
      from: RetainedRecord? = record,
      ledger: OrphanReportLedger = this.ledger,
      stuckJoins: UpdateRequiredLedger = this.stuckJoins,
  ): JoinTestBed {
    fixture.close()
    return JoinTestBed(
        test,
        files,
        from,
        remote,
        ids = ids,
        ledger = ledger,
        erasedElsewhere = erasedElsewhere,
        stuckJoins = stuckJoins,
    )
  }

  /** Runs startup selection and recovery. */
  fun start() {
    transitions.start()
    test.runCurrent()
  }

  /**
   * Fails the run at [step] after copying the files and the record, as a process kill leaves them.
   */
  fun killAt(step: Int) {
    harness.atCheckpoint = {
      if (it == SyncCheckpoint.AssociationStep(step)) {
        val copy = Files.createTempDirectory("join-killed").toFile()
        directory.copyRecursively(copy, overwrite = true)
        killed = Killed(copy, record)
        error("killed at step $step")
      }
    }
  }

  var killed: Killed? = null
    private set

  fun googleFiles(files: File = directory): List<String> =
      files
          .listFiles()
          .orEmpty()
          .map { it.name }
          .filter { it.startsWith("tallybook-") && it.endsWith(".db") }
          .map { it.removePrefix("tallybook-").removeSuffix(".db") }
          .filter { it != "guest" }
          .sorted()

  fun rowsOf(dataset: Dataset, files: File = directory): List<SyncAggregate> =
      withDatabase(dataset, files) { it.selectAllAggregates() }

  fun outbox(dataset: Dataset): Set<AggregateKey> =
      withDatabase(dataset) { database ->
        database.syncQueries
            .selectOutboxKeys()
            .executeAsList()
            .map { AggregateKey(it.table_name, it.row_id) }
            .toSet()
      }

  fun syncState(dataset: Dataset) =
      withDatabase(dataset) { SyncStateStore(it, Dispatchers.Unconfined).current() }

  fun <T> withDatabase(
      dataset: Dataset,
      files: File = directory,
      block: (TallybookDatabase) -> T,
  ): T {
    val driver = FileDatabaseDriverFactory(files).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }

  /** What a process kill leaves behind. */
  class Killed(val files: File, val record: RetainedRecord?)
}
