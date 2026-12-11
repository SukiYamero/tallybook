package com.kurobello.tallybook.feature.association.viewmodel

import com.kurobello.tallybook.core.data.dataset.APP_VERSION
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.DRIVE_BASE
import com.kurobello.tallybook.core.data.dataset.DRIVE_CHANGE
import com.kurobello.tallybook.core.data.dataset.DRIVE_DATASET
import com.kurobello.tallybook.core.data.dataset.GUEST_SEED_ROWS
import com.kurobello.tallybook.core.data.dataset.GUEST_USER_ROWS
import com.kurobello.tallybook.core.data.dataset.JoinTestBed
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.UpdateRequiredLedgerRig
import com.kurobello.tallybook.core.data.dataset.newerAppWriter
import com.kurobello.tallybook.core.data.dataset.newerSchemaChange
import com.kurobello.tallybook.core.data.dataset.newerSchemaDataset
import com.kurobello.tallybook.core.data.dataset.standardDataset
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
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
private const val POLL_ROUNDS = 500
private const val POLL_DELAY_MS = 10L
private const val READABLE_BASE = "base-drive-readable"
private const val NEWER_DEVICE_APP = "0.9.0"
private val OTHER_DATASET = checkNotNull(DatasetId.parse("0b0b0b0b-0b0b"))
private val GUEST_WITH_DATA = GUEST_SEED_ROWS + GUEST_USER_ROWS
private val SUBJECT = DRIVE_DATASET.subject
private val DRIVE_FILES = setOf(DRIVE_BASE, DRIVE_CHANGE)

/**
 * A dataset whose join ended on "update required" is not joined again by every launch: the next
 * process shows the same sheet without closing the guest or downloading anything, until the app or
 * the files Drive holds make it joinable. The entry is a hint that never blocks a dataset this app
 * can read.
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
        first.sheet<AssociationSheet.UpdateRequired>()
        val downloads = first.bed.remote.downloaded.size
        assertTrue(downloads > 0, "The first launch downloads Drive's files before it learns")

        val second = relaunch(first)

        second.sheet<AssociationSheet.UpdateRequired>()
        assertEquals(downloads, second.bed.remote.downloaded.size, "Nothing is downloaded")
        second.assertGuestUntouched()
      }

  @Test
  fun `a guest with data gets the update required sheet, not the join offer, in a new process`() =
      runTest {
        val first = stuckProcess()
        val downloads = first.bed.remote.downloaded.size

        val second = relaunch(first)

        second.sheet<AssociationSheet.UpdateRequired>()
        assertEquals(downloads, second.bed.remote.downloaded.size)
        second.assertGuestUntouched()
      }

  @Test
  fun `files the newer device adds later keep the dataset stuck without a download`() = runTest {
    val first = stuckProcess()
    val downloads = first.bed.remote.downloaded.size
    newerAppWriter(first.bed.remote)
        .newerSchemaChange("change-newer", movimientoAggregate("mov-newer", foreignStamp(41)))

    val second = relaunch(first)

    second.sheet<AssociationSheet.UpdateRequired>()
    assertEquals(downloads, second.bed.remote.downloaded.size)
    second.assertGuestUntouched()
  }

  @Test
  fun `a replaced base is offered again even when the dataset ID and the app are the same`() =
      runTest {
        val first = stuckProcess()
        first.bed.remote.stored.clear()
        first.bed.readableReplacement()

        val second = relaunch(first)

        second.sheet<AssociationSheet.Join>()
      }

  @Test
  fun `an app that supports a newer schema inspects the dataset again`() = runTest {
    val first = stuckProcess()

    val updated = relaunch(first, supportedSchema = CURRENT_SCHEMA_VERSION + 1)

    updated.sheet<AssociationSheet.Join>()
  }

  @Test
  fun `another app version inspects the dataset again`() = runTest {
    val first = stuckProcess()

    val updated = relaunch(first, appVersion = "1.0.1")

    updated.sheet<AssociationSheet.Join>()
  }

  @Test
  fun `a different dataset in Drive is offered normally`() = runTest {
    val first = stuckProcess()
    first.bed.remote.stored.clear()
    ForeignWriter(first.bed.remote, SyncCodec(), OTHER_DATASET, SUBJECT, FOREIGN_NODE)
        .standardDataset()

    val second = relaunch(first)

    second.sheet<AssociationSheet.Join>()
    assertEquals(
        OTHER_DATASET,
        assertIs<AssociationInspection.Join>(second.bed.association.inspect()).datasetId,
    )
  }

  @Test
  fun `a join that succeeds clears what an earlier one recorded`() = runTest {
    val first = stuckProcess()
    first.bed.remote.stored.clear()
    first.bed.driveDataset()

    assertTrue(first.bed.association.join(DRIVE_DATASET.id).await() != null)

    assertFalse(rig().has(SUBJECT))
  }

  @Test
  fun `an entry of an older app version does not block a readable dataset and is forgotten`() =
      runTest {
        rig().ledger(appVersion = NEWER_DEVICE_APP).remember(SUBJECT, DRIVE_DATASET.id, DRIVE_FILES)
        val device = firstLaunch(GUEST_WITH_DATA) { driveDataset() }

        device.sheet<AssociationSheet.Join>()
        device.joined()

        assertFalse(rig().has(SUBJECT))
      }

  @Test
  fun `an entry whose recorded files are gone does not block a readable dataset`() = runTest {
    rig().ledger().remember(SUBJECT, DRIVE_DATASET.id, setOf("base-that-was-replaced"))
    val device = firstLaunch(GUEST_WITH_DATA) { driveDataset() }

    device.sheet<AssociationSheet.Join>()
    device.joined()

    assertFalse(rig().has(SUBJECT))
  }

  @Test
  fun `an entry of another account never affects this account's readable dataset`() = runTest {
    rig().ledger().remember("another-subject", DRIVE_DATASET.id, DRIVE_FILES)
    val device = firstLaunch(GUEST_WITH_DATA) { driveDataset() }

    device.sheet<AssociationSheet.Join>()
    device.joined()

    assertTrue(rig().has("another-subject"), "The other account's entry is left as it was")
  }

  @Test
  fun `a corrupt stored value counts as not stuck and the join proceeds`() = runTest {
    rig().write(SUBJECT, "not a stored join")
    val device = firstLaunch(GUEST_WITH_DATA) { driveDataset() }

    device.sheet<AssociationSheet.Join>()
    device.joined()

    assertFalse(rig().has(SUBJECT))
  }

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

    suspend inline fun <reified S : AssociationSheet> sheet(): S = awaitSheet { it is S } as S

    // The transitions run on real dispatchers, so the virtual clock alone does not finish them. A
    // sheet of the wrong kind is waited out: the one on screen may be the one about to be replaced.
    suspend fun awaitSheet(accept: (AssociationSheet) -> Boolean): AssociationSheet {
      repeat(POLL_ROUNDS) {
        test.advanceUntilIdle()
        viewModel.uiState.value.sheet?.takeIf(accept)?.let {
          return it
        }
        withContext(Dispatchers.Default) { delay(POLL_DELAY_MS) }
      }
      fail("No sheet of the expected kind was shown, the last was ${viewModel.uiState.value.sheet}")
    }

    /** Confirms the join offer and waits until the dataset is retained. */
    suspend fun joined() {
      viewModel.onConfirm()
      repeat(POLL_ROUNDS) {
        test.advanceUntilIdle()
        if (bed.record?.dataset == DRIVE_DATASET) return
        withContext(Dispatchers.Default) { delay(POLL_DELAY_MS) }
      }
      fail("The dataset was not joined")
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

  /**
   * A first launch over a newer app's dataset whose join was confirmed and ended update required.
   */
  private suspend fun TestScope.stuckProcess(): Process {
    val first = firstLaunch(guestRows = GUEST_WITH_DATA)
    first.sheet<AssociationSheet.Join>()
    first.viewModel.onConfirm()
    first.sheet<AssociationSheet.UpdateRequired>()
    return first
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
      appVersion: String = APP_VERSION,
  ): Process {
    earlier.bed.fixture.close()
    val bed =
        earlier.bed.restart(stuckJoins = rig().ledger(appVersion, supportedSchema)).also(beds::add)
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
    ForeignWriter(remote, SyncCodec(), DRIVE_DATASET.id, SUBJECT, FOREIGN_NODE).standardDataset()
  }

  /** The same dataset after a compaction on another device: a new, readable base. */
  private fun JoinTestBed.readableReplacement() {
    ForeignWriter(remote, SyncCodec(), DRIVE_DATASET.id, SUBJECT, FOREIGN_NODE)
        .base(READABLE_BASE, listOf(movimientoAggregate("mov-drive", foreignStamp(10))))
  }
}
