package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_FORMER
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.platform.DeviceModel
import com.kurobello.tallybook.core.data.sync.DriveErasure
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.data.sync.FakeDriveClient
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.RecordingSyncTelemetry
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.data.sync.simulation.SimNetwork
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext

/** The accounts, datasets and rows the erasure tests share. */
internal object ErasureCast {
  val ACCOUNT_A: GoogleAccount = TEST_GOOGLE_ACCOUNT
  val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")

  val A_DATASET: Dataset.Google = TEST_GOOGLE_DATASET
  val A_FORMER = Dataset.Google(DatasetId.parse("0a1b2c3d-0002")!!, ACCOUNT_A.subject)
  val A_ORPHAN = Dataset.Google(DatasetId.parse("0a1b2c3d-0003")!!, ACCOUNT_A.subject)
  val B_DATASET = Dataset.Google(DatasetId.parse("0b0b0b0b-0001")!!, ACCOUNT_B.subject)
  val B_FORMER = Dataset.Google(DatasetId.parse("0b0b0b0b-0002")!!, ACCOUNT_B.subject)
  val B_ORPHAN = Dataset.Google(DatasetId.parse("0b0b0b0b-0003")!!, ACCOUNT_B.subject)
  val UNPROVABLE_ORPHAN = Dataset.Google(DatasetId.parse("0c0c0c0c-0001")!!, "nobody")

  val GUEST_ROW = movimientoAggregate("mov-guest", ownStamp(1))
  val A_ROW = movimientoAggregate("mov-a", ownStamp(2))
  val B_ROW = movimientoAggregate("mov-b", ownStamp(3))
}

/** Virtual time as a clock, so a wait is measured on the test scheduler. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SchedulerClock(private val scheduler: TestCoroutineScheduler) : Clock {
  override fun now(): Instant = Instant.fromEpochMilliseconds(scheduler.currentTime)
}

private val GRANT = DriveAccessGrant("seed", GoogleScopes.driveAccess)
private val FILE_BYTES = byteArrayOf(1, 2, 3)

/** A device name the test sets; `null` is a device with no usable name. */
internal class FakeDeviceModel(var name: String?) : DeviceModel {
  override fun name(): String? = name
}

private object BedNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

/** The real store except that the erase marker can be made to fail, hang or be observed. */
internal class MarkerSpy(
    private val delegate: FakeRetainedDatasetRepository,
    private val gate: ErasureGate,
) : RetainedDatasetRepository by delegate {
  var failMarks = false
  var markCalls = 0
    private set

  /** Whether the gate was held when the marker was asked for; `null` before it was. */
  var gateHeldAtMark: Boolean? = null
    private set

  var beforeMark: suspend () -> Unit = {}

  override suspend fun markGoogleErasePending(subject: String, plan: ErasePlan): DataOutcome<Unit> {
    markCalls++
    gateHeldAtMark = gate.isHeld(subject)
    beforeMark()
    return if (failMarks) {
      DataOutcome.Failure(DataError.Local(IOException("DataStore")))
    } else {
      delegate.markGoogleErasePending(subject, plan)
    }
  }
}

/**
 * A phone running the app's dataset machinery over real files, linked to account A, with the Google
 * erasure on top and [remote] as Drive. [state] is what the retained store holds when it starts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ErasureBed(
    private val test: TestScope,
    val directory: File,
    state: RetainedState,
    val remote: SyncRemote,
    userInfoEngine: MockEngine = subjectEngine(),
    withRecovery: Boolean = false,
) {
  val files = LocalDataBed(directory)
  val fixture = TransitionsFixture(test, directory, requireGoogleFile = true)
  val gate = fixture.gate
  val retained = MarkerSpy(fixture.retained, gate)
  val network = SimNetwork()
  val telemetry = RecordingSyncTelemetry()
  val artifacts = FakeLocalArtifacts()
  val reached = mutableListOf<SyncCheckpoint>()
  var atCheckpoint: suspend (SyncCheckpoint) -> Unit = {}

  private val checkpoints = SyncCheckpoints {
    reached += it
    atCheckpoint(it)
  }
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  val faults = FaultyDeletes(fixture.factory)
  val storage = AssociationStorage(fixture.controller, faults, BedNode, dispatcher)
  val driveClient = FakeDriveClient()
  private val tokens =
      VerifiedDriveTokens(
          driveClient,
          fixture.links,
          GoogleApiTransport(createGoogleHttpClient(userInfoEngine)),
      )
  private val eraser =
      RetainedDatasetEraser(
          fixture.controller,
          retained,
          storage,
          artifacts,
          files.protectedCopies,
          gate,
      )
  val guestEraser = GuestEraser(retained, fixture.controller, storage, DataFailureReporter.None)
  private val owedSignOut = OwedSignOut(retained, fixture.links)

  // The startup recovery of the production graph: it runs the guest-copy step of a pending erase.
  private val recovery =
      if (withRecovery) {
        DatasetRecovery(
            retained,
            storage,
            guestEraser,
            NoOrphanLedger,
            RecordingOrphanReporter(),
            fixture.links,
            DataFailureReporter.None,
            owedSignOut,
            guestCopyEraser = { eraser },
        )
      } else {
        StartupRecovery.None
      }
  val transitions: DatasetTransitions = fixture.transitions(test.backgroundScope, recovery)

  val deviceModel = FakeDeviceModel("Test phone")

  /** Every interactive owner proof the erasure asked for, and what the person did there. */
  val ownerProofs = mutableListOf<Dataset.Google>()
  var ownerProofResult: GoogleAccessResult<GoogleAccount> = GoogleAccessResult.Success(ACCOUNT_A)

  val erasure =
      GoogleAccountErasure(
          transitions = transitions,
          datasets = fixture.controller,
          retained = retained,
          accountLinks = fixture.links,
          eraser = eraser,
          storage = storage,
          gate = gate,
          checkpoints = checkpoints,
          owedSignOut = owedSignOut,
          deviceModel = deviceModel,
          ownerProof = {
            ownerProofs += it
            ownerProofResult
          },
          driveFor = { OwnerDrive(it, tokens, remote, pause = {}) },
          erasureFor = { DriveErasure(it, telemetry, checkpoints, wait = {}) },
      )

  val resumer =
      PendingErasureResumer(
          erasure = erasure,
          transitions = transitions,
          retained = retained,
          accountLinks = fixture.links,
          network = network,
          foreground = fixture.foreground,
          scope = test.backgroundScope,
          clock = SchedulerClock(test.testScheduler),
      )

  init {
    fixture.retained.set(state)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
  }

  val records: List<RetainedRecord>
    get() = fixture.retained.current.records

  fun recordOf(account: GoogleAccount): RetainedRecord? =
      fixture.retained.current.recordOf(account.subject)

  val epoch: Long?
    get() = (fixture.controller.active.value as? ActiveDataset.Open)?.session?.epoch

  val selection: StartupSelection?
    get() = (transitions.state.value as? TransitionState.Idle)?.selection

  /** Lets the network stay down long enough for the resumer to count the wait. */
  fun offlineSettled() {
    test.advanceTimeBy(OFFLINE_SETTLE + 1.milliseconds)
    test.runCurrent()
  }

  /** Starts the app: startup selection opens whatever the stores say. */
  fun start(): ErasureBed {
    transitions.start()
    test.runCurrent()
    return this
  }

  /** Runs the erasure to its end, the way the confirmation does. */
  suspend fun erase(): ErasureOutcome? = erasure.erase().also { test.runCurrent() }.await()

  /**
   * Runs what is due until [condition] holds. The Drive fake answers on its own threads, so a bare
   * `runCurrent` can return before a call that was started has come back.
   */
  suspend fun settleUntil(what: String, condition: () -> Boolean) {
    repeat(SETTLE_ROUNDS) {
      test.runCurrent()
      if (condition()) return
      withContext(Dispatchers.Default) { delay(SETTLE_PAUSE_MS) }
    }
    error("Timed out waiting for: $what")
  }

  fun close() = fixture.close()

  /** A database of [dataset] holding [row]; the guest's is created when missing. */
  fun seed(dataset: Dataset, row: SyncAggregate) {
    if (dataset is Dataset.Google && !files.exists(dataset)) files.writeDatabase(dataset)
    withFile(dataset) { it.upsertAggregateRaw(row) }
  }

  fun rowsOf(dataset: Dataset): List<SyncAggregate> = withFile(dataset) { it.selectAllAggregates() }

  fun stage(dataset: Dataset.Google, fileId: String) =
      withFile(dataset) { it.syncQueries.updateStagedFile(fileId, "change", "sha", "md5", 1) }

  private fun <T> withFile(dataset: Dataset, block: (TallybookDatabase) -> T): T {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }

  companion object {
    private const val SETTLE_ROUNDS = 500
    private const val SETTLE_PAUSE_MS = 10L

    fun subjectEngine(subject: String = ACCOUNT_A.subject) = MockEngine {
      respond(
          """{"sub":"$subject"}""",
          HttpStatusCode.OK,
          headersOf(HttpHeaders.ContentType, "application/json"),
      )
    }
  }
}

internal fun newFakeDrive() = FakeDrive(Random(7)) { Instant.parse("2026-12-08T10:00:00Z") }

internal suspend fun FakeDrive.seedFile(
    id: String,
    kind: SyncFileKind,
    dataset: String = "dataset-a",
) =
    create(
        GRANT,
        id,
        SyncFileProperties(
            kind = kind,
            datasetId = checkNotNull(DatasetId.parse(dataset)),
            node = "node",
            formatVersion = 1,
            sha256 = "0".repeat(64),
            contentHash = "content".takeIf { kind == SyncFileKind.Base },
            manifestSha256 = "manifest".takeIf { kind == SyncFileKind.Base },
            supersedes = emptyList(),
        ),
        FILE_BYTES,
    )

/** A retained store of account A, optionally with B's record beside it. */
internal fun retainedOf(vararg records: RetainedRecord) = RetainedState(records.toList())

internal fun recordA(
    claim: GuestClaim = GuestClaim.None,
    former: Dataset.Google? = null,
    marked: ErasePlan? = null,
) = RetainedRecord(A_DATASET, claim, former?.id, marked)

internal fun recordB(claim: GuestClaim = GuestClaim.None, former: Dataset.Google? = B_FORMER) =
    RetainedRecord(B_DATASET, claim, former?.id)

internal fun linkOf(account: GoogleAccount) = DataOutcome.Success(AccountLink.Google(account))
