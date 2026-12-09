package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.StoredFile
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val WINNER = googleOf(LOWER_ID)
private val LOSER = googleOf(HIGHER_ID)
private val FIRST_ID: DatasetId = DatasetId.parse("00000000-0001")!!

/** Makes the winner's base unreadable the way a damaged download would, keeping the original. */
internal fun AuditedRemote.damage(fileId: String): StoredFile {
  val original = stored.getValue(fileId)
  val bytes = original.bytes.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
  stored[fileId] = StoredFile(original.properties, bytes)
  return original
}

/**
 * A lower dataset this device can never apply must not freeze it: only failures that say so count
 * toward the hold, and nothing but a convergence that completes ends it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceHoldTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("converge-hold").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `the third permanent failure holds the convergence and shows no blocking error`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.damage(WINNER_BASE)

    assertNull(bed.convergence.converge(LOWER_ID).await())
    assertFailed(bed)
    assertEquals(ConvergenceBlock(LOWER_ID, 1), bed.blockOf())
    retry(bed)
    assertEquals(ConvergenceBlock(LOWER_ID, 2), bed.blockOf())
    assertFalse(checkNotNull(bed.blockOf()).isHeld)
    retry(bed)

    assertEquals(ConvergenceBlock(LOWER_ID, 3), bed.blockOf())
    assertTrue(checkNotNull(bed.blockOf()).isHeld)
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    assertEquals(LOSER, bed.fixture.openDataset())
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles(), "No file of the winner is left")
    assertEquals(1, bed.repeated().size)
  }

  @Test
  fun `a held convergence answers false on every retry and keeps counting`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.damage(WINNER_BASE)
    bed.holdConvergence()

    assertEquals(false, bed.convergence.converge(LOWER_ID).await())

    assertEquals(ConvergenceBlock(LOWER_ID, 4), bed.blockOf())
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    assertEquals(LOSER, bed.fixture.openDataset())
  }

  @Test
  fun `the hold survives a restart`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.damage(WINNER_BASE)
    bed.holdConvergence()
    bed.fixture.controller.close()

    val restarted = bed.restart().also(beds::add)
    restarted.start()

    assertEquals(LOSER, restarted.fixture.openDataset())
    assertEquals(ConvergenceBlock(LOWER_ID, 3), restarted.blockOf())
  }

  @Test
  fun `network and Drive failures never count and never release the hold`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.damage(WINNER_BASE)

    assertNull(bed.convergence.converge(LOWER_ID).await())
    assertEquals(ConvergenceBlock(LOWER_ID, 1), bed.blockOf())
    for (operation in listOf("list", "download")) {
      bed.remote.failAlways(operation, GoogleApiError.Network)
      repeat(4) {
        assertFailedWithRetry(bed)
        assertEquals(ConvergenceBlock(LOWER_ID, 1), bed.blockOf(), "$operation never counts")
      }
      bed.remote.failAlways(operation, null)
    }
    bed.remote.failAlways("download", GoogleApiError.Transient)
    repeat(4) { assertFailedWithRetry(bed) }
    bed.remote.failAlways("download", null)

    retry(bed)
    retry(bed)

    assertEquals(ConvergenceBlock(LOWER_ID, 3), bed.blockOf(), "Only the permanent ones counted")
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
  }

  @Test
  fun `a transient failure after the hold neither releases it nor raises a blocking error`() =
      runTest {
        val bed = bed().apply { loserOnDrive() }
        bed.remote.damage(WINNER_BASE)
        bed.holdConvergence()
        bed.remote.failAlways("download", GoogleApiError.Network)

        repeat(3) { assertEquals(false, bed.convergence.converge(LOWER_ID).await()) }

        assertEquals(ConvergenceBlock(LOWER_ID, 3), bed.blockOf())
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
        assertEquals(LOSER, bed.fixture.openDataset())
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
      }

  @Test
  fun `a cancelled convergence neither counts nor releases the hold`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.damage(WINNER_BASE)
    assertNull(bed.convergence.converge(LOWER_ID).await())
    bed.remote.onDownload = { throw CancellationException("the app stopped") }

    assertFailsWith<CancellationException> { bed.convergence.converge(LOWER_ID).await() }

    bed.remote.onDownload = {}
    assertEquals(ConvergenceBlock(LOWER_ID, 1), bed.blockOf())
    assertEquals(LOSER, bed.fixture.openDataset())
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
  }

  @Test
  fun `a winner whose base is of another owner counts as permanent`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    ForeignWriter(bed.remote, SyncCodec(), LOWER_ID, "another-subject", FOREIGN_NODE)
        .base(WINNER_BASE, winnerRows())

    assertNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(ConvergenceBlock(LOWER_ID, 1), bed.blockOf())
  }

  @Test
  fun `a held convergence into a readable winner completes and ends the hold`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    val original = bed.remote.damage(WINNER_BASE)
    bed.holdConvergence()
    bed.remote.stored[WINNER_BASE] = original

    assertEquals(true, bed.convergence.converge(LOWER_ID).await())

    assertEquals(WINNER, bed.fixture.openDataset())
    assertEquals(listOf(LOWER_ID.value), bed.googleFiles())
    assertNull(bed.blockOf(WINNER))
  }

  @Test
  fun `a request for a winner that is not the held one starts a new streak`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    bed.remote.damage(WINNER_BASE)
    bed.holdConvergence()
    // Another lower dataset appears: it is lower than the held one and must not be blocked by it.
    winnerWriter(bed.remote, FIRST_ID)
        .base("base-first", listOf(movimientoAggregate("mov-first", foreignStamp(12))))
    bed.remote.damage("base-first")

    assertNull(bed.convergence.converge(FIRST_ID).await())

    assertEquals(ConvergenceBlock(FIRST_ID, 1), bed.blockOf())
  }

  // Helpers.

  private suspend fun JoinTestBed.holdConvergence() {
    assertNull(convergence.converge(LOWER_ID).await())
    retry(this)
    retry(this)
    assertTrue(checkNotNull(blockOf()).isHeld)
  }

  private fun JoinTestBed.blockOf(dataset: Dataset.Google = LOSER): ConvergenceBlock? =
      syncState(dataset)?.convergenceBlock

  private fun JoinTestBed.repeated() =
      harness.telemetry.events.filter { it.key == SyncEventKey.REPEATED_FAILURE }

  private fun assertFailed(bed: JoinTestBed) {
    assertEquals(
        TransitionKind.Converge,
        assertIs<TransitionState.Failed>(bed.transitions.state.value).kind,
    )
  }

  private suspend fun retry(bed: JoinTestBed) {
    assertIs<TransitionState.Failed>(bed.transitions.state.value).retry()
    bed.transitions.state.first { it !is TransitionState.Working }
  }

  /** The run fails with the blocking error, and the person's Retry runs again. */
  private suspend fun assertFailedWithRetry(bed: JoinTestBed) {
    retry(bed)
    assertFailed(bed)
    assertNotNull(bed.fixture.openDataset())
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
