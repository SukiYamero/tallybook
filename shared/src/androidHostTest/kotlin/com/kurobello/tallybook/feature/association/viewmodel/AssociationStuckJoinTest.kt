package com.kurobello.tallybook.feature.association.viewmodel

import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.DRIVE_DATASET
import com.kurobello.tallybook.core.data.dataset.GUEST_SEED_ROWS
import com.kurobello.tallybook.core.data.dataset.GUEST_USER_ROWS
import com.kurobello.tallybook.core.data.dataset.JoinTestBed
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.UpdateRequiredLedgerRig
import com.kurobello.tallybook.core.data.dataset.newerAppWriter
import com.kurobello.tallybook.core.data.dataset.newerSchemaDataset
import com.kurobello.tallybook.core.data.dataset.standardDataset
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private val CURRENT_SCHEMA_VERSION = SyncCodec.CURRENT_SCHEMA_VERSION
private const val QUIET_ROUNDS = 5
private const val REAL_DELAY_MS = 10L
private val OTHER_DATASET = checkNotNull(DatasetId.parse("0b0b0b0b-0b0b"))
private val GUEST_WITH_DATA = GUEST_SEED_ROWS + GUEST_USER_ROWS

/**
 * A dataset whose join ended on "update required" is not joined again by every launch: the next
 * process shows the same sheet without closing the guest or downloading anything, until the app
 * supports a newer schema or Drive names another dataset.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssociationStuckJoinTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()
  private val rigs = mutableListOf<UpdateRequiredLedgerRig>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("stuck-join").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    rigs.forEach { it.close() }
    directory.deleteRecursively()
  }

  @Test
  fun `a seeds-only guest whose join ended update required is not joined again by a new process`() =
      runTest {
        val first = firstLaunch(guestRows = GUEST_SEED_ROWS)
        assertIs<AssociationSheet.UpdateRequired>(first.sheet())
        val downloads = first.bed.remote.downloaded.size
        assertTrue(downloads > 0, "The first launch downloads Drive's files before it learns")

        val second = relaunch(first)

        assertIs<AssociationSheet.UpdateRequired>(second.sheet())
        assertEquals(downloads, second.bed.remote.downloaded.size, "Nothing is downloaded")
        second.assertGuestUntouched()
      }

  @Test
  fun `a guest with data gets the update required sheet, not the join offer, in a new process`() =
      runTest {
        val first = firstLaunch(guestRows = GUEST_WITH_DATA)
        assertIs<AssociationSheet.Join>(first.sheet())
        first.viewModel.onConfirm()
        assertIs<AssociationSheet.UpdateRequired>(first.sheet())
        val downloads = first.bed.remote.downloaded.size

        val second = relaunch(first)

        assertIs<AssociationSheet.UpdateRequired>(second.sheet())
        assertEquals(downloads, second.bed.remote.downloaded.size)
        second.assertGuestUntouched()
      }

  @Test
  fun `an app that supports a newer schema inspects the dataset again`() = runTest {
    val first = firstLaunch(guestRows = GUEST_WITH_DATA)
    assertIs<AssociationSheet.Join>(first.sheet())
    first.viewModel.onConfirm()
    assertIs<AssociationSheet.UpdateRequired>(first.sheet())

    val updated = relaunch(first, supportedSchema = CURRENT_SCHEMA_VERSION + 1)

    assertIs<AssociationSheet.Join>(updated.sheet())
  }

  @Test
  fun `a different dataset in Drive is offered normally`() = runTest {
    val first = firstLaunch(guestRows = GUEST_WITH_DATA)
    assertIs<AssociationSheet.Join>(first.sheet())
    first.viewModel.onConfirm()
    assertIs<AssociationSheet.UpdateRequired>(first.sheet())
    first.bed.remote.stored.clear()
    ForeignWriter(first.bed.remote, SyncCodec(), OTHER_DATASET, DRIVE_DATASET.subject, FOREIGN_NODE)
        .standardDataset()

    val second = relaunch(first)

    assertIs<AssociationSheet.Join>(second.sheet())
    assertEquals(
        OTHER_DATASET,
        assertIs<AssociationInspection.Join>(second.bed.association.inspect()).datasetId,
    )
  }

  @Test
  fun `the stuck state of one account is not applied to another`() = runTest {
    rig().ledger().remember("another-subject", DRIVE_DATASET.id)
    val device = firstLaunch(guestRows = GUEST_WITH_DATA) { driveDataset() }

    assertIs<AssociationSheet.Join>(device.sheet())
  }

  @Test
  fun `a join that succeeds clears what an earlier one recorded`() = runTest {
    val first = firstLaunch(guestRows = GUEST_WITH_DATA)
    assertIs<AssociationSheet.Join>(first.sheet())
    first.viewModel.onConfirm()
    assertIs<AssociationSheet.UpdateRequired>(first.sheet())
    first.bed.remote.stored.clear()
    first.bed.driveDataset()
    assertNotNull(first.bed.association.join(DRIVE_DATASET.id).await())

    assertFalse(rig().ledger().isRemembered(DRIVE_DATASET.subject, DRIVE_DATASET.id))
  }

  // Helpers.

  private inner class Process(val bed: JoinTestBed, private val test: TestScope) {
    val activeStates = mutableListOf<ActiveDataset>()
    val transitions = mutableListOf<TransitionState>()

    val viewModel =
        AssociationViewModel(
            DatasetAssociationGateway(bed.transitions, bed.association),
            bed.fixture.foreground,
            storeLink = null,
            scope = test.backgroundScope,
        )

    // The transitions run on real dispatchers, so the virtual clock alone does not finish them.
    suspend fun sheet(): AssociationSheet? {
      var quiet = 0
      while (quiet < QUIET_ROUNDS) {
        test.advanceUntilIdle()
        quiet = if (bed.transitions.state.value is TransitionState.Working) 0 else quiet + 1
        withContext(Dispatchers.Default) { delay(REAL_DELAY_MS) }
      }
      return viewModel.uiState.value.sheet
    }

    fun assertGuestUntouched() {
      assertTrue(
          transitions.none {
            it is TransitionState.Working && it.kind == TransitionKind.AssociationJoin
          },
          "No join runs",
      )
      assertTrue(activeStates.none { it is ActiveDataset.Closing }, "The guest is never closed")
      val open = assertIs<ActiveDataset.Open>(bed.fixture.controller.active.value)
      assertEquals(Dataset.Guest, open.session.dataset)
      assertNull(bed.record)
    }
  }

  private fun TestScope.firstLaunch(
      guestRows: List<SyncAggregate>,
      drive: JoinTestBed.() -> Unit = { newerAppWriter(remote).newerSchemaDataset() },
  ): Process {
    val bed = JoinTestBed(this, directory, stuckJoins = rig().ledger()).also(beds::add)
    bed.drive()
    bed.harness.seedGuest(guestRows)
    return process(bed)
  }

  private fun TestScope.relaunch(
      earlier: Process,
      supportedSchema: Int = CURRENT_SCHEMA_VERSION,
  ): Process {
    earlier.bed.fixture.close()
    val bed = earlier.bed.restart(stuckJoins = rig().ledger(supportedSchema)).also(beds::add)
    return process(bed)
  }

  // The collectors start before the startup selection so they see the very first states.
  private fun TestScope.process(bed: JoinTestBed): Process {
    val process = Process(bed, this)
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
      bed.fixture.controller.active.collect { process.activeStates += it }
    }
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
      bed.transitions.state.collect { process.transitions += it }
    }
    bed.start()
    return process
  }

  // DataStore allows one instance per file, so every process of a test shares the rig.
  private fun TestScope.rig(): UpdateRequiredLedgerRig =
      rigs.firstOrNull() ?: UpdateRequiredLedgerRig(directory, this).also(rigs::add)

  private fun JoinTestBed.driveDataset() {
    ForeignWriter(remote, SyncCodec(), DRIVE_DATASET.id, DRIVE_DATASET.subject, FOREIGN_NODE)
        .standardDataset()
  }
}
