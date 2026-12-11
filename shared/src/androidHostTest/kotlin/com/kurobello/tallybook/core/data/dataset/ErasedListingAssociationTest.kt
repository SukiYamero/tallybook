package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.listedFile
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private const val LOWER = "0a0a0a0a-0a0a"
private const val HIGHER = "0b0b0b0b-0b0b"
private val ALL_GUEST_ROWS = GUEST_SEED_ROWS + GUEST_USER_ROWS

private fun marker(vararg named: String) =
    SyncFile.EraseMarker(
        fileId = "marker-${named.joinToString("-")}",
        datasetIds = named.map { checkNotNull(DatasetId.parse(it)) }.toSet(),
        erasedAt = Instant.fromEpochMilliseconds(5),
        device = null,
    )

/**
 * A dataset an erase marker names is absent from the association: it is never offered to join,
 * never the lowest ID that decides a target, and never a convergence winner.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ErasedListingAssociationTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("erased-listing").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  // The inspector.

  @Test
  fun `a marker for the only dataset in Drive leaves the guest data to move to a new dataset`() =
      runTest {
        val harness = inspectorHarness().apply { seedGuest(ALL_GUEST_ROWS) }
        harness.remote.listedOnly += listedFile("erased-chg", dataset = LOWER)
        harness.remote.listedOnly +=
            listedFile("erased-base", dataset = LOWER, kind = SyncFileKind.Base)
        harness.remote.listedOnly += marker(LOWER)

        assertIs<AssociationInspection.Offer>(harness.association.inspect())
      }

  @Test
  fun `a marker for the only dataset with a seeds-only guest offers nothing to join`() = runTest {
    val harness = inspectorHarness().apply { seedGuest(GUEST_SEED_ROWS) }
    harness.remote.listedOnly += listedFile("erased-chg", dataset = LOWER)
    harness.remote.listedOnly += marker(LOWER)

    assertEquals(AssociationInspection.SeedsOnly, harness.association.inspect())
  }

  @Test
  fun `a marker for a lower dataset and a new higher one joins the new one`() = runTest {
    val harness = inspectorHarness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("erased-chg", dataset = LOWER)
    harness.remote.listedOnly += marker(LOWER)
    harness.remote.listedOnly += listedFile("new-chg", dataset = HIGHER)

    assertEquals(
        id(HIGHER),
        assertIs<AssociationInspection.Join>(harness.association.inspect()).datasetId,
    )
  }

  @Test
  fun `a marker for a higher dataset and a new lower one joins the new one`() = runTest {
    val harness = inspectorHarness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("erased-chg", dataset = HIGHER)
    harness.remote.listedOnly += marker(HIGHER)
    harness.remote.listedOnly += listedFile("new-chg", dataset = LOWER)

    assertEquals(
        id(LOWER),
        assertIs<AssociationInspection.Join>(harness.association.inspect()).datasetId,
    )
  }

  @Test
  fun `an unreadable base and a newer format file of an erased dataset block nothing`() = runTest {
    val harness = inspectorHarness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly +=
        SyncFile.Unreadable("bad", "missing:sha256", SyncFileKind.Base, datasetId = id(LOWER))
    harness.remote.listedOnly +=
        SyncFile.Unrecognized("newer", "change", formatVersion = 9, datasetId = id(LOWER))
    harness.remote.listedOnly += marker(LOWER)

    assertIs<AssociationInspection.Offer>(harness.association.inspect())
  }

  @Test
  fun `a corrupt marker hides nothing`() = runTest {
    val harness = inspectorHarness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("c1", dataset = LOWER)
    harness.remote.listedOnly += SyncFile.UnreadableMarker("corrupt", "invalid:idCount")

    assertEquals(
        id(LOWER),
        assertIs<AssociationInspection.Join>(harness.association.inspect()).datasetId,
    )
  }

  // The join.

  @Test
  fun `a target that became marked since the inspection asks to inspect again`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(ALL_GUEST_ROWS)
    bed.remote.listedOnly += marker(DRIVE_DATASET.id.value)
    val changes = targetChanges(bed)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(1, changes.size)
    assertEquals(guest, bed.harness.guestRows())
    assertNull(bed.record)
    assertEquals(emptyList(), bed.googleFiles())
    assertEquals(0, bed.remote.count("download"))
  }

  @Test
  fun `a marker that appears while the join builds fails it and leaves the guest alone`() =
      runTest {
        val bed = bed().apply { drive.standardDataset() }
        val guest = bed.guest(ALL_GUEST_ROWS)
        var lists = 0
        bed.remote.onList = {
          if (++lists == 2) bed.remote.listedOnly += marker(DRIVE_DATASET.id.value)
        }

        assertNull(bed.association.join(DRIVE_DATASET.id).await())

        assertEquals(guest, bed.harness.guestRows())
        assertNull(bed.record)
        assertEquals(emptyList(), bed.googleFiles())
        assertEquals(
            listOf(DataOperation.DATASET_JOIN),
            bed.failures.failures.map { it.first }.filter { it == DataOperation.DATASET_JOIN },
        )
      }

  // The convergence.

  @Test
  fun `a marked lower dataset is never a convergence winner`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.listedOnly += marker(LOWER_ID.value)

    assertEquals(true, bed.convergence.converge(LOWER_ID).await())

    assertEquals(googleOf(HIGHER_ID), bed.fixture.openDataset())
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
    assertNull(bed.syncState(googleOf(HIGHER_ID))?.convergenceBlock)
    assertEquals(0, bed.remote.count("download"))
  }

  @Test
  fun `a marker that appears between the revalidation and the build leaves the loser unchanged`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(googleOf(HIGHER_ID))
        val recordBefore = bed.record
        var lists = 0
        bed.remote.onList = { if (++lists == 2) bed.remote.listedOnly += marker(LOWER_ID.value) }

        assertNull(bed.convergence.converge(LOWER_ID).await())

        assertEquals(googleOf(HIGHER_ID), bed.fixture.openDataset())
        assertEquals(recordBefore, bed.record)
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
        assertEquals(before, bed.rowsOf(googleOf(HIGHER_ID)))
        assertEquals(
            ConvergenceBlock(LOWER_ID, 1),
            bed.syncState(googleOf(HIGHER_ID))?.convergenceBlock,
            "It counts as a permanent reason",
        )
      }

  private suspend fun JoinTestBed.loserOnDrive() {
    winnerWriter(remote).winnerDataset()
    associate(loserRows())
    publishBase("base-loser")
  }

  private fun id(raw: String): DatasetId = checkNotNull(DatasetId.parse(raw))

  private fun TestScope.inspectorHarness(): AssociationHarness {
    val fixture = TransitionsFixture(this, directory).also(fixtures::add)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    return AssociationHarness(
        fixture,
        fixture.transitions(backgroundScope),
        this,
        SyncCodec(),
        remote = AuditedRemote(),
    )
  }

  private fun TestScope.bed(): JoinTestBed =
      JoinTestBed(this, File(directory, "device").also { it.mkdirs() }, ids = fixedId(HIGHER_ID))
          .also(beds::add)

  private fun TestScope.targetChanges(bed: JoinTestBed): List<Unit> {
    val changes = mutableListOf<Unit>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
      bed.association.targetChanged.collect { changes += it }
    }
    return changes
  }
}
