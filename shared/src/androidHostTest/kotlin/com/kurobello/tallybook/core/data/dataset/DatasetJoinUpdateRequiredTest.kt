package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val GUEST_ROWS =
    GUEST_SEED_ROWS + GUEST_USER_ROWS + movimientoAggregate("mov-mine", ownStamp(9))

/**
 * Drive files written by a newer app (same sync-file format, higher database schema) cannot be
 * joined by any retry, so the join ends on the update-required sheet and changes nothing, instead
 * of the blocking failure whose Retry fails the same way forever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatasetJoinUpdateRequiredTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("join-update-required").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `a base of a newer schema ends on update required and changes nothing`() = runTest {
    val bed = bed().apply { newerAppWriter(remote).newerSchemaDataset() }
    assertJoinNeedsNewerApp(bed)
  }

  @Test
  fun `a change file of a newer schema ends on update required and changes nothing`() = runTest {
    val bed =
        bed().apply {
          drive.standardDataset()
          newerAppWriter(remote)
              .newerSchemaChange("change-newer", movimientoAggregate("mov-newer", ownStamp(40)))
        }
    assertJoinNeedsNewerApp(bed)
  }

  @Test
  fun `the dataset can be joined once the files are readable`() = runTest {
    val bed = bed().apply { newerAppWriter(remote).newerSchemaDataset() }
    val guest = bed.guest(GUEST_ROWS)
    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
    assertNull(bed.record)

    bed.remote.stored.clear()
    bed.drive.standardDataset()
    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(DRIVE_DATASET, bed.fixture.openDataset())
    assertEquals(RetainedRecord(DRIVE_DATASET, guestClaim = GuestClaim.Moved), bed.record)
    assertEquals(guest, bed.harness.guestRows())
  }

  @Test
  fun `a guest with only predefined data ends on update required as well`() = runTest {
    val bed = bed().apply { newerAppWriter(remote).newerSchemaDataset() }
    val guest = bed.guest(GUEST_SEED_ROWS)
    val signals = updateRequiredSignals(bed)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(1, signals.size)
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(guest, bed.harness.guestRows())
    assertNull(bed.record)
  }

  @Test
  fun `while another account holds the guest claim the join leaves claims and guest alone`() =
      runTest {
        val bed = bed().apply { newerAppWriter(remote).newerSchemaDataset() }
        val other = Dataset.Google(DatasetId.parse("dataset-b-0001")!!, "subject-B")
        val claimed = RetainedRecord(other, guestClaim = GuestClaim.Moved)
        bed.fixture.retained.set(RetainedState(listOf(claimed)))
        val guest = bed.guest(GUEST_ROWS)
        bed.start()
        val signals = updateRequiredSignals(bed)

        assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

        assertEquals(1, signals.size)
        assertEquals(RetainedState(listOf(claimed)), bed.fixture.retained.current)
        assertEquals(listOf<Dataset>(DRIVE_DATASET), bed.fixture.factory.deleted)
        assertEquals(emptyList(), bed.googleFiles())
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(guest, bed.harness.guestRows())
      }

  // Every other permanent failure of the apply stays a failure.

  @Test
  fun `a base of another owner still fails the join with a retry`() = runTest {
    val bed =
        bed().apply {
          ForeignWriter(remote, SyncCodec(), DRIVE_DATASET.id, "another-subject", "other-node")
              .base(DRIVE_BASE, listOf(movimientoAggregate("mov-drive", ownStamp(10))))
        }
    assertJoinFails(bed)
  }

  @Test
  fun `an unreadable base still fails the join with a retry`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    bed.remote.damage(DRIVE_BASE)
    assertJoinFails(bed)
  }

  // Helpers.

  private suspend fun TestScope.assertJoinNeedsNewerApp(bed: JoinTestBed) {
    val guest = bed.guest(GUEST_ROWS)
    val signals = updateRequiredSignals(bed)
    val targetChanges = mutableListOf<Unit>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
      bed.association.targetChanged.collect { targetChanges += it }
    }

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(1, signals.size)
    assertEquals(emptyList(), targetChanges)
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    assertEquals(listOf<Dataset>(DRIVE_DATASET), bed.fixture.factory.deleted)
    assertEquals(emptyList(), bed.googleFiles())
    assertNull(bed.record)
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(guest, bed.harness.guestRows())
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), bed.fixture.links.state.value)
    assertEquals(
        emptyList(),
        bed.failures.failures.filter { it.first == DataOperation.DATASET_JOIN },
    )
    assertEquals(
        1,
        bed.harness.telemetry.events.count { it.key == SyncEventKey.NEWER_FORMAT },
    )
  }

  private suspend fun TestScope.assertJoinFails(bed: JoinTestBed) {
    val guest = bed.guest(GUEST_ROWS)
    val signals = updateRequiredSignals(bed)

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(emptyList(), signals)
    assertEquals(
        TransitionKind.AssociationJoin,
        assertIs<TransitionState.Failed>(bed.transitions.state.value).kind,
    )
    assertEquals(
        listOf<Class<*>>(PrivateApplyFailure.ApplyBlocked::class.java),
        bed.failures.failures
            .filter { it.first == DataOperation.DATASET_JOIN }
            .map { it.second::class.java },
    )
    assertEquals(emptyList(), bed.googleFiles())
    assertNull(bed.record)
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(guest, bed.harness.guestRows())
    assertTrue(bed.fixture.factory.deleted.all { it == DRIVE_DATASET })
  }

  private fun TestScope.updateRequiredSignals(bed: JoinTestBed): List<Unit> {
    val signals = mutableListOf<Unit>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
      bed.association.updateRequired.collect { signals += it }
    }
    return signals
  }

  private fun TestScope.bed(): JoinTestBed = JoinTestBed(this, directory).also { beds += it }
}
