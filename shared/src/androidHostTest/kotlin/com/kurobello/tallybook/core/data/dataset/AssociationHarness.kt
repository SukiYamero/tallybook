package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FakeDriveClient
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.RecordingSyncTelemetry
import com.kurobello.tallybook.core.data.sync.SEED_STAMP
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.WallClock
import com.kurobello.tallybook.core.data.sync.categoriaAggregate
import com.kurobello.tallybook.core.data.sync.cuentaAggregate
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

private object OwnNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

internal val GUEST_USER_ROWS: List<SyncAggregate> =
    listOf(
        movimientoAggregate("mov-1", ownStamp(1)),
        movimientoAggregate("mov-2", ownStamp(2), deleted = ownStamp(2)),
        categoriaAggregate("cat-user", ownStamp(3)),
        // Migration 6 stamped legacy custom categorías SEED; they are still the person's.
        categoriaAggregate("cat-legacy", SEED_STAMP),
        cuentaAggregate("cue-a", ownStamp(4)),
    )

internal val GUEST_SEED_ROWS: List<SyncAggregate> =
    listOf(
        cuentaAggregate("cuenta_efectivo_cop", SEED_STAMP),
        SyncAggregate.of(
            DatasetPreferenceRow(id = 1, monedaPrincipal = "COP", updatedAt = SEED_STAMP)
        ),
        categoriaAggregate("cat-system", SEED_STAMP, origen = "sistema"),
    )

/**
 * A real [DatasetAssociation] over the fixture's controller, file-backed drivers and a fake Drive.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class AssociationHarness(
    val fixture: TransitionsFixture,
    val transitions: DatasetTransitions,
    scope: TestScope,
    codec: SyncCodec = SyncCodec(),
    changeClock: ChangeClock = HybridChangeClock(WallClock(), OwnNode),
    ids: DatasetIdFactory = DatasetIdFactory.Random,
    val telemetry: RecordingSyncTelemetry = RecordingSyncTelemetry(),
    val failures: RecordingDataFailures = RecordingDataFailures(),
    val remote: AuditedRemote = AuditedRemote(),
    erasedElsewhere: ErasedElsewhereSink = ErasedElsewhereSink.None,
    stuckJoins: UpdateRequiredLedger = UpdateRequiredLedger.None,
) {
  val client = FakeDriveClient()
  val reached = mutableListOf<SyncCheckpoint>()
  var atCheckpoint: suspend (SyncCheckpoint) -> Unit = {}

  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(scope.testScheduler)
  private val wall = WallClock()
  private val userInfo =
      createGoogleHttpClient(
          MockEngine {
            respond(
                """{"sub":"${TEST_GOOGLE_ACCOUNT.subject}"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
          }
      )
  private val tokens = VerifiedDriveTokens(client, fixture.links, GoogleApiTransport(userInfo))

  private val storage = AssociationStorage(fixture.controller, fixture.factory, OwnNode, dispatcher)

  private val checkpoints = SyncCheckpoints {
    reached += it
    atCheckpoint(it)
  }

  private val driveFor = { owner: Dataset.Google -> OwnerDrive(owner, tokens, remote, pause = {}) }

  val association =
      DatasetAssociation(
          transitions = transitions,
          datasets = fixture.controller,
          accountLinks = fixture.links,
          retained = fixture.retained,
          inspector =
              AssociationInspector(
                  accountLinks = fixture.links,
                  retained = fixture.retained,
                  guestUserData =
                      DatabaseGuestUserDataSource(
                          fixture.controller,
                          fixture.factory,
                          dispatcher,
                          DataFailureReporter.None,
                      ),
                  driveFor = driveFor,
                  storage = storage,
                  sizeCheck = BaseSizeCheck(codec, OwnNode, wall, dispatcher),
                  stuckJoins = stuckJoins,
                  ids = ids,
              ),
          storage = storage,
          changeClock = changeClock,
          joiner =
              DatasetJoin(
                  datasets = fixture.controller,
                  retained = fixture.retained,
                  storage = storage,
                  changeClock = changeClock,
                  driveFor = driveFor,
                  codec = codec,
                  checkpoints = checkpoints,
                  telemetry = telemetry,
                  failures = failures,
              ),
          ids = ids,
          checkpoints = checkpoints,
          stuckJoins = stuckJoins,
      )

  val convergence =
      DatasetConvergence(
          transitions = transitions,
          datasets = fixture.controller,
          retained = fixture.retained,
          storage = storage,
          changeClock = changeClock,
          driveFor = driveFor,
          codec = codec,
          checkpoints = checkpoints,
          telemetry = telemetry,
          failures = failures,
          erasedElsewhere = erasedElsewhere,
      )

  /** Writes [rows] into the guest file through a connection of its own. */
  fun seedGuest(rows: List<SyncAggregate>) {
    val driver = fixture.factory.createDriver(Dataset.Guest)
    try {
      val database = TallybookDatabase(driver)
      rows.forEach { database.upsertAggregateRaw(it) }
    } finally {
      driver.close()
    }
  }

  /** What the guest file holds, read through a connection of its own. */
  fun guestRows(): List<SyncAggregate> = rowsOf(Dataset.Guest)

  fun rowsOf(dataset: Dataset): List<SyncAggregate> {
    val driver = fixture.factory.createDriver(dataset)
    try {
      return TallybookDatabase(driver).selectAllAggregates()
    } finally {
      driver.close()
    }
  }
}

internal class RecordingDataFailures : DataFailureReporter {
  val failures = mutableListOf<Pair<DataOperation, Throwable>>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += operation to cause
  }
}
