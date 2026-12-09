package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.StoredFile
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.listingInput
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.network.google.GoogleApiError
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val WINNER = googleOf(LOWER_ID)
private val LOSER = googleOf(HIGHER_ID)

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceFailureTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("converge-failure").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  // Failure injection at each step of the convergence: the run fails in this process.

  @Test
  fun `a failure after step 21 leaves the loser open`() = runTest { assertFailsBeforeSwitch(21) }

  @Test
  fun `a failure after step 22 leaves the loser open`() = runTest { assertFailsBeforeSwitch(22) }

  @Test
  fun `a failure after step 23 leaves the loser open`() = runTest { assertFailsBeforeSwitch(23) }

  @Test
  fun `a failure after step 24 leaves the loser open`() = runTest { assertFailsBeforeSwitch(24) }

  @Test
  fun `a failure after step 25 leaves the loser open`() = runTest { assertFailsBeforeSwitch(25) }

  @Test
  fun `a failure after step 26 leaves the winner open and a retry deletes the loser's file`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(LOSER).movable()
        bed.failAt(26)

        assertNull(bed.convergence.converge(LOWER_ID).await())

        assertEquals(WINNER, bed.fixture.openDataset())
        assertEquals(
            RetainedDatasetRecord(WINNER, guestPendingErase = true, convergedFrom = HIGHER_ID),
            bed.record,
        )
        assertEquals(listOf(LOWER_ID.value, HIGHER_ID.value), bed.googleFiles())
        assertFailed(bed)

        retry(bed)

        assertEquals(WINNER, bed.fixture.openDataset())
        assertEquals(RetainedDatasetRecord(WINNER, guestPendingErase = true), bed.record)
        assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
        assertHolds(bed.rowsOf(WINNER), before)
      }

  @Test
  fun `a failure after step 26 is finished by startup recovery after a restart`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    val before = bed.rowsOf(LOSER).movable()
    bed.failAt(26)
    assertNull(bed.convergence.converge(LOWER_ID).await())
    bed.fixture.controller.close()

    val restarted = bed.restart().also(beds::add)
    restarted.start()

    assertEquals(WINNER, restarted.fixture.openDataset())
    assertEquals(RetainedDatasetRecord(WINNER, guestPendingErase = true), restarted.record)
    assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
    assertHolds(restarted.rowsOf(WINNER), before)
  }

  @Test
  fun `a failure after step 27 changes nothing, the loser is gone and the winner is open`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(LOSER).movable()
        bed.failAt(27)

        assertNull(bed.convergence.converge(LOWER_ID).await())

        assertEquals(WINNER, bed.fixture.openDataset())
        assertEquals(RetainedDatasetRecord(WINNER, guestPendingErase = true), bed.record)
        assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
        assertHolds(bed.rowsOf(WINNER), before)
      }

  // A process kill: the files and the record as they were at the step, restarted.

  @Test
  fun `a kill before the winner exists or while it is building leaves one dataset`() = runTest {
    for (step in 21..24) {
      val bed = bed("kill-$step").apply { loserOnDrive() }
      val before = bed.rowsOf(LOSER)
      bed.killAt(step)
      assertNull(bed.convergence.converge(LOWER_ID).await())
      val killed = checkNotNull(bed.killed)
      bed.fixture.controller.close()

      val restarted = bed.restart(killed.files, killed.record).also(beds::add)
      restarted.start()

      assertEquals(LOSER, restarted.fixture.openDataset(), "Step $step")
      assertEquals(listOf(HIGHER_ID.value), restarted.googleFiles(), "Step $step")
      assertEquals(before, restarted.rowsOf(LOSER), "Step $step")
      assertRetains(restarted, LOSER)
      restarted.fixture.controller.close()
    }
  }

  @Test
  fun `a kill after the winner is ready keeps the loser open and the next convergence finishes`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        val before = bed.rowsOf(LOSER).movable()
        bed.killAt(25)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        bed.fixture.controller.close()

        val restarted = bed.restart(killed.files, killed.record).also(beds::add)
        restarted.start()

        assertEquals(LOSER, restarted.fixture.openDataset())
        assertRetains(restarted, LOSER)
        assertNotNull(restarted.convergence.converge(LOWER_ID).await())

        assertEquals(WINNER, restarted.fixture.openDataset())
        assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
        assertHolds(restarted.rowsOf(WINNER), before)
      }

  @Test
  fun `a kill between the record switch and the file delete is finished by recovery`() = runTest {
    for (step in listOf(26, 27)) {
      val bed = bed("kill-$step").apply { loserOnDrive() }
      val before = bed.rowsOf(LOSER).movable()
      bed.killAt(step)
      assertNull(bed.convergence.converge(LOWER_ID).await())
      val killed = checkNotNull(bed.killed)
      bed.fixture.controller.close()

      val restarted = bed.restart(killed.files, killed.record).also(beds::add)
      restarted.start()

      assertEquals(WINNER, restarted.fixture.openDataset(), "Step $step")
      assertEquals(listOf(LOWER_ID.value), restarted.googleFiles(), "Step $step")
      assertEquals(
          RetainedDatasetRecord(WINNER, guestPendingErase = true),
          restarted.record,
          "Step $step",
      )
      assertHolds(restarted.rowsOf(WINNER), before)
      restarted.fixture.controller.close()
    }
  }

  // A convergence that cannot finish is visible and never a loop.

  @Test
  fun `an unreadable winner base shows Failed, keeps the loser and raises the event on the third`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        bed.corrupt(WINNER_BASE)
        val before = bed.rowsOf(LOSER)

        assertNull(bed.convergence.converge(LOWER_ID).await())
        assertFailed(bed)
        assertEquals(emptyList(), bed.repeated())
        assertEquals(LOSER, bed.fixture.openDataset())

        retry(bed)
        assertEquals(emptyList(), bed.repeated())
        retry(bed)

        val events = bed.repeated()
        assertEquals(1, events.size)
        assertEquals(SyncReasonCode.UNKNOWN, events.single().reason)
        assertEquals(mapOf(SyncCountKey.FAILURE_STREAK to 3), events.single().counts)
        retry(bed)
        assertEquals(1, bed.repeated().size, "Only the third failure raises it")
        assertEquals(
            List(4) { DataOperation.DATASET_CONVERGE },
            bed.failures.failures.map { it.first },
        )
        assertEquals(LOSER, bed.fixture.openDataset())
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
        assertEquals(before, bed.rowsOf(LOSER))
        val text = bed.harness.telemetry.text()
        assertFalse(HIGHER_ID.value in text || LOWER_ID.value in text, text)
      }

  @Test
  fun `after a failed convergence the loser's next listing asks to converge again`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.failOnce("list", GoogleApiError.Network)

    assertNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(LOSER, bed.fixture.openDataset())
    val decision =
        SyncStateStore(bed.sessionDatabase(), Dispatchers.Unconfined).let { state ->
          analyze(state.listingInput(bed.remote.listedFiles(), HIGHER_ID))
        }
    assertEquals(ListingDecision.ConvergeTo(LOWER_ID), decision)
  }

  @Test
  fun `a failure is reported once with no content`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.failAlways("list", GoogleApiError.Network)

    assertNull(bed.convergence.converge(LOWER_ID).await())

    val (operation, error) = bed.failures.failures.single()
    assertEquals(DataOperation.DATASET_CONVERGE, operation)
    assertIs<PrivateApplyFailure.ListingFailed>(error)
    val text = error.stackTraceToString().substringBefore("\tat ")
    assertFalse(HIGHER_ID.value in text || LOWER_ID.value in text, text)
  }

  @Test
  fun `an earlier winner file that holds progress is never touched and the convergence fails`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        bed.killAt(25)
        assertNull(bed.convergence.converge(LOWER_ID).await())
        val killed = checkNotNull(bed.killed)
        bed.fixture.controller.close()
        val restarted = bed.restart(killed.files, killed.record).also(beds::add)
        restarted.start()
        restarted.withDatabase(WINNER) { it.syncQueries.updateVerifiedBase("base-kept") }
        val kept = restarted.rowsOf(WINNER)

        assertNull(restarted.convergence.converge(LOWER_ID).await())

        assertEquals(kept, restarted.rowsOf(WINNER))
        assertEquals(LOSER, restarted.fixture.openDataset())
        assertEquals(
            listOf<Class<*>>(ConvergenceFailure.EarlierAttemptKept::class.java),
            restarted.failures.failures.map { it.second::class.java },
        )
      }

  // Helpers.

  private suspend fun TestScope.assertFailsBeforeSwitch(step: Int) {
    val bed = bed().apply { loserOnDrive() }
    val before = bed.rowsOf(LOSER)
    bed.failAt(step)

    assertNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(LOSER, bed.fixture.openDataset())
    assertEquals(RetainedDatasetRecord(LOSER, guestPendingErase = true), bed.record)
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles(), "No file of the winner is left")
    assertEquals(before, bed.rowsOf(LOSER))
    assertFailed(bed)
    bed.fixture.controller.close()

    val restarted = bed.restart().also(beds::add)
    restarted.start()
    assertEquals(LOSER, restarted.fixture.openDataset())
    assertEquals(listOf(HIGHER_ID.value), restarted.googleFiles())
    assertEquals(before, restarted.rowsOf(LOSER))
    assertRetains(restarted, LOSER)
    assertNotNull(restarted.convergence.converge(LOWER_ID).await())
    assertEquals(WINNER, restarted.fixture.openDataset())
    assertEquals(listOf(LOWER_ID.value), restarted.googleFiles())
    assertHolds(restarted.rowsOf(WINNER), before.movable())
  }

  /** The record names [dataset] and no former one; the guest erase may have cleared its flag. */
  private fun assertRetains(bed: JoinTestBed, dataset: Dataset.Google) {
    assertEquals(dataset, checkNotNull(bed.record).dataset)
    assertNull(checkNotNull(bed.record).convergedFrom)
  }

  private fun assertFailed(bed: JoinTestBed) {
    val state = assertIs<TransitionState.Failed>(bed.transitions.state.value)
    assertEquals(TransitionKind.Converge, state.kind)
  }

  /** No row of [before] is lost: the winner holds it, or a row that beat it by its stamp. */
  private fun assertHolds(rows: List<SyncAggregate>, before: List<SyncAggregate>) {
    val held = rows.associateBy { it.key }
    before.forEach { row ->
      val now = checkNotNull(held[row.key]) { "A row of the loser is missing" }
      assertTrue(now.stamp >= row.stamp, "A row of the loser went back to an older version")
    }
  }

  // The run suspends on Drive calls that complete on other threads, so it is awaited by state.
  private suspend fun retry(bed: JoinTestBed) {
    assertIs<TransitionState.Failed>(bed.transitions.state.value).retry()
    bed.transitions.state.first { it !is TransitionState.Working }
  }

  private fun JoinTestBed.repeated() =
      harness.telemetry.events.filter { it.key == SyncEventKey.REPEATED_FAILURE }

  private fun JoinTestBed.failAt(step: Int) {
    harness.atCheckpoint = { if (it == AssociationStep(step)) error("injected at step $step") }
  }

  private fun JoinTestBed.corrupt(fileId: String) {
    val file = remote.stored.getValue(fileId)
    val bytes = file.bytes.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
    remote.stored[fileId] = StoredFile(file.properties, bytes)
  }

  private suspend fun JoinTestBed.loserOnDrive() {
    winnerWriter(remote).winnerDataset()
    associate(loserRows())
    publishBase("base-loser")
  }

  private fun TestScope.bed(name: String = "device"): JoinTestBed {
    val files = File(directory, name).also { it.mkdirs() }
    return JoinTestBed(this, files, remote = AuditedRemote(), ids = fixedId(HIGHER_ID))
        .also(beds::add)
  }
}
