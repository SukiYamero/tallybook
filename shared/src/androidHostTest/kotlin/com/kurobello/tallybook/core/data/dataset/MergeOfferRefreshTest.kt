package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.feature.association.viewmodel.AssociationGateway
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val SHARED_ROW = movimientoAggregate("mov-shared", ownStamp(1))
private val GUEST_ONLY_ROW = movimientoAggregate("mov-guest-only", ownStamp(2))

private object OfferNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private object NoArtifacts : LocalArtifacts {
  override suspend fun clearExports(owner: ExportOwner): DataOutcome<Unit> =
      DataOutcome.Success(Unit)
}

private class TransitionsOnlyGateway(override val transition: StateFlow<TransitionState>) :
    AssociationGateway {
  override val targetChanged: Flow<Unit> = emptyFlow()
  override val updateRequired: Flow<Unit> = emptyFlow()

  override suspend fun inspect(ignoreStuck: Boolean): AssociationInspection =
      error("Not used by this test")

  override suspend fun guestCounts(): AssociationCounts? = null

  override fun createFromSeeds(): Deferred<Unit?> = CompletableDeferred(Unit)

  override fun move(): Deferred<Unit?> = CompletableDeferred(Unit)

  override fun join(datasetId: DatasetId): Deferred<Unit?> = CompletableDeferred(Unit)

  override fun mergeGuestInto(dataset: Dataset.Google): Deferred<Unit?> = CompletableDeferred(Unit)
}

/**
 * The merge offer of the open Google selection follows the guest claim and the guest data while the
 * process lives, without re-running the whole selection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MergeOfferRefreshTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val google = TEST_GOOGLE_DATASET

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("merge-offer").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  private class World(
      val fixture: TransitionsFixture,
      val transitions: DatasetTransitions,
      val cycles: GuestEraseCheck,
      val erasure: GuestErasure,
      val viewModel: AssociationViewModel,
  ) {
    val selection: StartupSelection?
      get() = (transitions.state.value as? TransitionState.Idle)?.selection
  }

  /** A phone linked to Google whose dataset holds [googleRows] and whose guest holds the rest. */
  private fun TestScope.world(
      record: RetainedRecord,
      googleRows: List<SyncAggregate> = listOf(SHARED_ROW),
      googleFile: Boolean = true,
  ): World {
    write(Dataset.Guest, SHARED_ROW, GUEST_ONLY_ROW)
    if (googleFile) {
      write(google, *googleRows.toTypedArray()) { database ->
        database.syncQueries.updateVerifiedBase("base-1")
        database.syncQueries.deleteAllOutbox()
      }
    }
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true)
    fixtures += fixture
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    val guestData =
        DatabaseGuestUserDataSource(
            fixture.controller,
            fixture.factory,
            dispatcher,
            DataFailureReporter.None,
        )
    fixture.guestHasUserData = { guestData.hasUserData() }
    fixture.retained.set(record)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)
    val storage = AssociationStorage(fixture.controller, fixture.factory, OfferNode, dispatcher)
    val eraser =
        GuestEraser(fixture.retained, fixture.controller, storage, DataFailureReporter.None)
    val cycles = GuestEraseTrigger(transitions, eraser, backgroundScope)
    val erasure =
        GuestErasure(
            transitions,
            fixture.controller,
            fixture.retained,
            GuestDataWipe(storage, fixture.retained, { NoArtifacts }, fixture.links),
        )
    val viewModel =
        AssociationViewModel(
            TransitionsOnlyGateway(transitions.state),
            fixture.foreground,
            scope = backgroundScope,
        )
    transitions.start()
    runCurrent()
    return World(fixture, transitions, cycles, erasure, viewModel)
  }

  private fun TestScope.finishCycle(world: World) {
    world.cycles.cycleCompleted()
    runCurrent()
  }

  private fun record(claim: GuestClaim) = RetainedRecord(google, claim)

  @Test
  fun `a claim released in the same run offers the merge to its owner`() = runTest {
    val world = world(record(GuestClaim.Moved))
    assertEquals(google, world.fixture.openDataset())
    assertEquals(StartupSelection.OpenGoogle(google, offerMergeGuest = false), world.selection)
    assertFalse(world.viewModel.offerAvailable.value)

    finishCycle(world)

    assertEquals(GuestClaim.None, world.fixture.retained.only?.guestClaim)
    assertEquals(StartupSelection.OpenGoogle(google, offerMergeGuest = true), world.selection)
    assertTrue(world.viewModel.offerAvailable.value)
  }

  @Test
  fun `a guest the eraser deletes leaves no merge offer`() = runTest {
    val world = world(record(GuestClaim.Moved), googleRows = listOf(SHARED_ROW, GUEST_ONLY_ROW))

    finishCycle(world)

    assertFalse(world.fixture.factory.exists(Dataset.Guest))
    assertEquals(GuestClaim.None, world.fixture.retained.only?.guestClaim)
    assertEquals(StartupSelection.OpenGoogle(google, offerMergeGuest = false), world.selection)
    assertFalse(world.viewModel.offerAvailable.value)
  }

  @Test
  fun `a guest erase with the Google session open ends the merge offer by signing out`() = runTest {
    val world = world(record(GuestClaim.None))
    world.transitions.retrySelection()
    runCurrent()
    assertEquals(StartupSelection.OpenGoogle(google, offerMergeGuest = true), world.selection)
    assertTrue(world.viewModel.offerAvailable.value)

    assertNotNull(world.erasure.erase().also { runCurrent() }.await())

    assertEquals(Dataset.Guest, world.fixture.openDataset())
    assertEquals(StartupSelection.OpenGuest(offerAssociation = false), world.selection)
    assertFalse(world.viewModel.offerAvailable.value)
  }

  @Test
  fun `the refresh never forgets a record whose file is missing`() = runTest {
    val world = world(record(GuestClaim.Moved), googleFile = false)
    val missing = DataError.RetainedDatasetFileMissing(google)
    assertEquals(missing, assertIs<StartupSelection.GuestWithError>(world.selection).reason)

    finishCycle(world)

    assertEquals(record(GuestClaim.Moved), world.fixture.retained.only)
    assertEquals(missing, assertIs<StartupSelection.GuestWithError>(world.selection).reason)
  }

  private fun write(
      dataset: Dataset,
      vararg rows: SyncAggregate,
      extra: (TallybookDatabase) -> Unit = {},
  ) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      val database = TallybookDatabase(driver)
      val store = SyncStateStore(database, Dispatchers.Unconfined)
      if (dataset is Dataset.Google && store.current() == null) {
        database.transaction {
          with(store) { this@transaction.create(dataset.subject, AssociationState.Ready) }
        }
        database.syncQueries.deleteAllOutbox()
      }
      rows.forEach { database.upsertAggregateRaw(it) }
      extra(database)
    } finally {
      driver.close()
    }
  }
}
