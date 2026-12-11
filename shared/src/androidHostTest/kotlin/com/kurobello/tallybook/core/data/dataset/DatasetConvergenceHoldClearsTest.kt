package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.hidingErased
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val LOSER = googleOf(HIGHER_ID)
private const val OTHER_WINNER_BASE = "base-winner-again"

/**
 * The finding that a winner needs a newer app lasts for the process, but only for the files it was
 * made from: a listing in which the winner is gone, or lacks one of those files (a compaction
 * replaced the base), ends it, and the next request judges the convergence afresh. A file that only
 * appears next to them, as every edit of the newer device adds one, does not.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceHoldClearsTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("convergence-hold-clears").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `a listing of the same files keeps the hold`() = runTest {
    val bed = heldBed()

    bed.convergence.newerApp.listed(bed.listing())

    assertEquals(LOWER_ID, bed.convergence.newerApp.winner())
  }

  @Test
  fun `a listing without the winner clears the hold`() = runTest {
    val bed = heldBed()
    bed.remote.stored.remove(WINNER_BASE)

    bed.convergence.newerApp.listed(bed.listing())

    assertNull(bed.convergence.newerApp.winner())
  }

  @Test
  fun `an erase marker that names the winner clears the hold`() = runTest {
    val bed = heldBed()
    bed.remote.markers["marker-winner"] =
        SyncFile.EraseMarker(
            fileId = "marker-winner",
            datasetIds = setOf(LOWER_ID),
            erasedAt = Instant.fromEpochMilliseconds(1_800_000_000_000),
            device = null,
        )

    bed.convergence.newerApp.listed(bed.listing())

    assertNull(bed.convergence.newerApp.winner())
  }

  @Test
  fun `a new change file of the winner keeps the hold`() = runTest {
    val bed = heldBed()
    newerAppWriter(bed.remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
        .newerSchemaChange("change-newer", movimientoAggregate("mov-newer", foreignStamp(41)))

    bed.convergence.newerApp.listed(bed.listing())

    assertEquals(LOWER_ID, bed.convergence.newerApp.winner())
  }

  @Test
  fun `a new change file of the winner neither retries nor converges`() = runTest {
    val bed = heldBed()
    val calls = mutableListOf<DatasetId>()
    val trigger = trigger(bed, calls)
    trigger.requested(LOWER_ID)
    runCurrent()
    newerAppWriter(bed.remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
        .newerSchemaChange("change-newer", movimientoAggregate("mov-newer", foreignStamp(41)))

    trigger.listed(bed.listing())
    trigger.requested(LOWER_ID)
    runCurrent()

    assertEquals(emptyList(), calls)
    assertEquals(true, trigger.needsNewerApp(LOWER_ID))
  }

  @Test
  fun `a new base next to the old files clears the hold`() = runTest {
    val bed = heldBed()
    newerAppWriter(bed.remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
        .newerSchemaBase(OTHER_WINNER_BASE, winnerRows())

    bed.convergence.newerApp.listed(bed.listing())

    assertNull(bed.convergence.newerApp.winner())
  }

  @Test
  fun `a replaced base lets the next request converge again`() = runTest {
    val bed = heldBed()
    val calls = mutableListOf<DatasetId>()
    val trigger = trigger(bed, calls)
    trigger.requested(LOWER_ID)
    runCurrent()
    bed.remote.stored.remove(WINNER_BASE)
    newerAppWriter(bed.remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
        .newerSchemaBase(OTHER_WINNER_BASE, winnerRows())

    trigger.listed(bed.listing())
    trigger.requested(LOWER_ID)
    runCurrent()

    assertEquals(listOf(LOWER_ID), calls)
  }

  @Test
  fun `a winner whose base changed clears the hold and is judged afresh`() = runTest {
    val bed = heldBed()
    bed.remote.stored.remove(WINNER_BASE)
    newerAppWriter(bed.remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
        .newerSchemaBase(OTHER_WINNER_BASE, winnerRows())

    bed.convergence.newerApp.listed(bed.listing())
    assertNull(bed.convergence.newerApp.winner())

    assertEquals(false, bed.convergence.converge(LOWER_ID).await(), "Still a newer app's files")
    assertEquals(LOWER_ID, bed.convergence.newerApp.winner())
    bed.convergence.newerApp.listed(bed.listing())
    assertEquals(LOWER_ID, bed.convergence.newerApp.winner(), "The new files are the finding")
  }

  @Test
  fun `a winner that became readable converges once the hold is cleared`() = runTest {
    val bed = heldBed()
    bed.remote.stored.clear()
    winnerWriter(bed.remote).base(OTHER_WINNER_BASE, winnerRows())
    bed.publishBase("base-loser")

    bed.convergence.newerApp.listed(bed.listing())
    assertNull(bed.convergence.newerApp.winner())

    assertEquals(true, bed.convergence.converge(LOWER_ID).await())
    assertEquals(googleOf(LOWER_ID), bed.fixture.openDataset())
  }

  @Test
  fun `files of other datasets in the listing do not clear the hold`() = runTest {
    val bed = heldBed()
    ForeignWriter(bed.remote, SyncCodec(), HIGHER_ID, LOSER.subject, FOREIGN_NODE)
        .change("change-loser-other-device", movimientoAggregate("mov-other", foreignStamp(50)))

    bed.convergence.newerApp.listed(bed.listing())

    assertEquals(LOWER_ID, bed.convergence.newerApp.winner())
  }

  @Test
  fun `a listing with no hold changes nothing`() = runTest {
    val bed = bed()

    bed.convergence.newerApp.listed(emptyList())

    assertNull(bed.convergence.newerApp.winner())
  }

  private suspend fun TestScope.heldBed(): JoinTestBed {
    val bed = bed()
    newerAppWriter(bed.remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
        .newerSchemaBase(WINNER_BASE, winnerRows())
    bed.associate(loserRows())
    bed.publishBase("base-loser")
    assertEquals(false, bed.convergence.converge(LOWER_ID).await())
    assertEquals(LOWER_ID, bed.convergence.newerApp.winner())
    return bed
  }

  /** The listing a cycle works on: the erase markers and the datasets they name are hidden. */
  private suspend fun JoinTestBed.listing(): List<SyncFile> =
      assertIs<GoogleApiResult.Success<Listing>>(remote.list(DriveAccessGrant("token", emptySet())))
          .value
          .hidingErased()
          .files

  private fun TestScope.trigger(bed: JoinTestBed, calls: MutableList<DatasetId>) =
      DatasetConvergenceTrigger(
          converge = { winner ->
            calls += winner
            bed.convergence.converge(winner)
          },
          foreground = AppForeground().apply { set(true) },
          scope = backgroundScope,
          newerApp = bed.convergence.newerApp::winner,
          onListing = bed.convergence.newerApp::listed,
      )

  private fun TestScope.bed(): JoinTestBed {
    val files = File(directory, "device").also { it.mkdirs() }
    return JoinTestBed(this, files, remote = AuditedRemote(), ids = fixedId(HIGHER_ID))
        .also(beds::add)
  }
}
