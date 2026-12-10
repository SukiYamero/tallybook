package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private fun markerNaming(named: DatasetId) =
    SyncFile.EraseMarker(
        fileId = "marker-${named.value}",
        datasetIds = setOf(named),
        erasedAt = Instant.fromEpochMilliseconds(5),
        device = "Pixel 8",
    )

/** What a sync cycle's sink hears, persisted through the retained store as the reaction does. */
private class RecordingSink(private val test: TestScope, private val bed: () -> JoinTestBed) :
    ErasedElsewhereSink {
  val requests = mutableListOf<ErasedElsewhereEvidence>()

  override fun requested(owner: Dataset.Google, namedIds: Set<DatasetId>, device: String?) {
    requests += ErasedElsewhereEvidence(owner, namedIds, device)
    test.backgroundScope.launch {
      bed().fixture.retained.markErasedElsewhere(owner.subject, namedIds, device)
    }
  }
}

/**
 * A convergence never moves the rows of a dataset a marker names into another dataset: the marker
 * can appear after the cycle that queued the request listed, and nothing else checks the loser.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ErasedLoserConvergenceTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("erased-loser").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `a marker naming the loser makes the request stale, persists the intent and merges nothing`() =
      runTest {
        val sink = RecordingSink(this) { beds.single() }
        val bed = bed(sink).apply { loserOnDrive() }
        val recordBefore = bed.record
        val rowsBefore = bed.rowsOf(googleOf(HIGHER_ID))
        bed.remote.listedOnly += markerNaming(HIGHER_ID)

        assertEquals(true, bed.convergence.converge(LOWER_ID).await())
        runCurrent()

        assertEquals(googleOf(HIGHER_ID), bed.fixture.openDataset())
        assertEquals(
            recordBefore?.copy(erasedElsewhere = ErasedElsewhereIntent("Pixel 8")),
            bed.record,
        )
        assertEquals(rowsBefore, bed.rowsOf(googleOf(HIGHER_ID)))
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
        assertEquals(0, bed.remote.count("download"))
        assertEquals(emptyList(), bed.reachedSteps.filter { it in CONVERGE_STEP_RANGE })
        assertEquals(
            listOf(googleOf(HIGHER_ID)),
            sink.requests.map { it.owner },
        )
        assertEquals(setOf(HIGHER_ID), sink.requests.single().namedIds)
        assertNull(bed.syncState(googleOf(HIGHER_ID))?.convergenceBlock)
      }

  @Test
  fun `a marker naming only the loser's pending former dataset also makes the request stale`() =
      runTest {
        val sink = RecordingSink(this) { beds.single() }
        val bed = bed(sink).apply { loserOnDrive() }
        bed.fixture.retained.set(checkNotNull(bed.record).copy(convergedFrom = MIDDLE_ID))
        val rowsBefore = bed.rowsOf(googleOf(HIGHER_ID))
        bed.remote.listedOnly += markerNaming(MIDDLE_ID)

        assertEquals(true, bed.convergence.converge(LOWER_ID).await())
        runCurrent()

        assertEquals(googleOf(HIGHER_ID), bed.fixture.openDataset())
        assertEquals(
            RetainedRecord(
                googleOf(HIGHER_ID),
                guestClaim = GuestClaim.Moved,
                convergedFrom = MIDDLE_ID,
                erasedElsewhere = ErasedElsewhereIntent("Pixel 8"),
            ),
            bed.record,
        )
        assertEquals(rowsBefore, bed.rowsOf(googleOf(HIGHER_ID)))
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
        assertEquals(0, bed.remote.count("download"))
      }

  @Test
  fun `a marker for another dataset of the account does not touch a convergence`() = runTest {
    val sink = RecordingSink(this) { beds.single() }
    val bed = bed(sink).apply { loserOnDrive() }
    bed.remote.listedOnly += markerNaming(MIDDLE_ID)

    assertNotNull(bed.convergence.converge(LOWER_ID).await())

    assertEquals(googleOf(LOWER_ID), bed.fixture.openDataset())
    assertEquals(emptyList(), sink.requests)
    assertNull(bed.record?.erasedElsewhere)
  }

  @Test
  fun `a marker naming the loser that appears while the winner is built leaves everything as it was`() =
      runTest {
        val sink = RecordingSink(this) { beds.single() }
        val bed = bed(sink).apply { loserOnDrive() }
        val recordBefore = bed.record
        val rowsBefore = bed.rowsOf(googleOf(HIGHER_ID))
        var lists = 0
        bed.remote.onList = { if (++lists == 2) bed.remote.listedOnly += markerNaming(HIGHER_ID) }

        assertEquals(true, bed.convergence.converge(LOWER_ID).await())
        runCurrent()

        assertEquals(
            recordBefore?.copy(erasedElsewhere = ErasedElsewhereIntent("Pixel 8")),
            bed.record,
        )
        assertEquals(rowsBefore, bed.rowsOf(googleOf(HIGHER_ID)))
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
        assertEquals(setOf(HIGHER_ID), sink.requests.single().namedIds)
        assertNull(bed.syncState(googleOf(HIGHER_ID))?.convergenceBlock)
      }

  @Test
  fun `a marker naming the loser that appears just before the record switches leaves the loser`() =
      runTest {
        val sink = RecordingSink(this) { beds.single() }
        val bed = bed(sink).apply { loserOnDrive() }
        val recordBefore = bed.record
        val rowsBefore = bed.rowsOf(googleOf(HIGHER_ID))
        var lists = 0
        bed.remote.onList = { if (++lists == 3) bed.remote.listedOnly += markerNaming(HIGHER_ID) }

        assertEquals(true, bed.convergence.converge(LOWER_ID).await())
        runCurrent()

        assertEquals(
            recordBefore?.copy(erasedElsewhere = ErasedElsewhereIntent("Pixel 8")),
            bed.record,
        )
        assertEquals(rowsBefore, bed.rowsOf(googleOf(HIGHER_ID)))
        assertEquals(listOf(HIGHER_ID.value), bed.googleFiles())
      }

  private suspend fun JoinTestBed.loserOnDrive() {
    winnerWriter(remote).winnerDataset()
    associate(loserRows())
    publishBase("base-loser")
  }

  private fun TestScope.bed(sink: ErasedElsewhereSink): JoinTestBed =
      JoinTestBed(
              this,
              File(directory, "device").also { it.mkdirs() },
              ids = fixedId(HIGHER_ID),
              erasedElsewhere = sink,
          )
          .also(beds::add)
}

private val CONVERGE_STEP_RANGE = AssociationSteps.CONVERGE.toList()
