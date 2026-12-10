package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val WINNER = googleOf(LOWER_ID)
private val LOSER = googleOf(HIGHER_ID)

/**
 * A winner written by a newer app cannot be applied by any retry: the convergence is held at once,
 * without the blocking failure and its Retry, and the loser goes on as it does for any held one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceUpdateRequiredTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("converge-update-required").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `a winner of a newer schema holds the convergence without a blocking failure`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    val loserRows = bed.rowsOf(LOSER)

    assertEquals(false, bed.convergence.converge(LOWER_ID).await())

    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    assertEquals(LOSER, bed.fixture.openDataset())
    assertEquals(loserRows, bed.rowsOf(LOSER))
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles(), "No file of the winner is left")
    assertEquals(LOSER, bed.record?.dataset)
    assertEquals(ConvergenceBlock(LOWER_ID, ConvergenceBlock.HOLD_STREAK), bed.blockOf())
    assertEquals(LOWER_ID, bed.convergence.newerAppWinner.value)
    assertEquals(1, bed.harness.telemetry.events.count { it.key == SyncEventKey.NEWER_FORMAT })
    assertEquals(
        emptyList(),
        bed.failures.failures.filter { it.first == DataOperation.DATASET_CONVERGE },
    )
    assertEquals(
        emptyList(),
        bed.harness.telemetry.events.filter { it.key == SyncEventKey.REPEATED_FAILURE },
    )
  }

  @Test
  fun `a winner whose change file is of a newer schema holds it as well`() = runTest {
    val bed =
        bed().apply {
          winnerWriter(remote).winnerDataset()
          newerAppWriter(remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
              .newerSchemaChange("change-newer", movimientoAggregate("mov-newer", foreignStamp(40)))
          associate(loserRows())
          publishBase("base-loser")
        }

    assertEquals(false, bed.convergence.converge(LOWER_ID).await())

    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    assertEquals(LOSER, bed.fixture.openDataset())
    assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
    assertEquals(LOWER_ID, bed.convergence.newerAppWinner.value)
  }

  @Test
  fun `every later run answers false and stays idle`() = runTest {
    val bed = bed().apply { loserOnDrive() }

    repeat(3) {
      assertEquals(false, bed.convergence.converge(LOWER_ID).await())
      assertIs<TransitionState.Idle>(bed.transitions.state.value)
      assertEquals(LOSER, bed.fixture.openDataset())
    }

    assertTrue(checkNotNull(bed.blockOf()).isHeld)
  }

  @Test
  fun `the convergence completes and the hold ends once the winner is readable`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    assertEquals(false, bed.convergence.converge(LOWER_ID).await())
    bed.remote.stored.clear()
    winnerWriter(bed.remote).winnerDataset()
    bed.publishBase("base-loser")

    assertEquals(true, bed.convergence.converge(LOWER_ID).await())

    assertEquals(WINNER, bed.fixture.openDataset())
    assertNull(bed.convergence.newerAppWinner.value)
    assertEquals(null, bed.syncState(WINNER)?.convergenceBlock)
  }

  @Test
  fun `a failure that is not about the version never says that a newer app is needed`() = runTest {
    val bed = bed().apply { loserOnDrive() }
    assertEquals(false, bed.convergence.converge(LOWER_ID).await())
    bed.remote.stored.clear()
    winnerWriter(bed.remote).winnerDataset()
    bed.remote.damage(WINNER_BASE)
    bed.publishBase("base-loser")

    bed.convergence.converge(LOWER_ID).await()

    assertNull(bed.convergence.newerAppWinner.value)
  }

  @Test
  fun `an unreadable winner stays a counted failure with a retry`() = runTest {
    val bed = bed().apply { loserOnDrive(newer = false) }
    bed.remote.damage(WINNER_BASE)

    assertEquals(null, bed.convergence.converge(LOWER_ID).await())

    assertEquals(
        TransitionKind.Converge,
        assertIs<TransitionState.Failed>(bed.transitions.state.value).kind,
    )
    assertEquals(ConvergenceBlock(LOWER_ID, 1), bed.blockOf())
    assertNull(bed.convergence.newerAppWinner.value)
  }

  // Helpers.

  private fun JoinTestBed.blockOf(): ConvergenceBlock? = syncState(LOSER)?.convergenceBlock

  private suspend fun JoinTestBed.loserOnDrive(newer: Boolean = true) {
    if (newer) {
      newerAppWriter(remote, LOWER_ID, TEST_GOOGLE_ACCOUNT.subject)
          .newerSchemaBase(WINNER_BASE, winnerRows())
    } else {
      winnerWriter(remote).winnerDataset()
    }
    associate(loserRows())
    publishBase("base-loser")
  }

  private fun TestScope.bed(): JoinTestBed {
    val files = File(directory, "device").also { it.mkdirs() }
    return JoinTestBed(this, files, remote = AuditedRemote(), ids = fixedId(HIGHER_ID))
        .also(beds::add)
  }
}
