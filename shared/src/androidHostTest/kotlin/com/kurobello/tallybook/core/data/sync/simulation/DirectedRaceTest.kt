package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private const val LOWEST = "a0a0a0a0-0000"
private const val MIDDLE = "b0b0b0b0-0000"
private const val HIGHEST = "c0c0c0c0-0000"

/**
 * Scenario 3, the association race (P2): devices that create their own dataset on an empty Drive
 * end on the lowest ID, hold the union of their rows, and the former datasets' files are deleted
 * only by a base of the winner that holds them.
 */
class DirectedRaceTest {
  @Test
  fun `the race ends on the lower dataset when device 0 holds it, device 0 held at step 5`() =
      race(listOf(LOWEST, MIDDLE), heldAtRetain = 0)

  @Test
  fun `the race ends on the lower dataset when device 1 holds it, device 0 held at step 5`() =
      race(listOf(MIDDLE, LOWEST), heldAtRetain = 0)

  @Test
  fun `the race ends on the lower dataset when device 1 holds it, device 1 held at step 5`() =
      race(listOf(MIDDLE, LOWEST), heldAtRetain = 1)

  @Test
  fun `with three devices the lowest dataset wins and the other two converge`() =
      runWorld(3, datasetIds = listOf(listOf(HIGHEST), listOf(LOWEST), listOf(MIDDLE))) {
        val scene = Scene(this)
        raceToCreate(heldAtRetain = 0)
        assertEquals(
            setOf(HIGHEST, LOWEST, MIDDLE),
            datasetIdsOpen().values.map { it.value }.toSet(),
        )

        scene.convergeAll()

        assertEquals(setOf(datasetId(LOWEST)), datasetIdsOpen().values.toSet())
        devices.forEach {
          assertEquals(3, it.liveMovimientos().size, "device ${it.index} holds the union")
        }
        scene.check()
        listOf(HIGHEST, MIDDLE).forEach {
          drive.assertFormerFilesDeletedByTheWinner(datasetId(it), datasetId(LOWEST))
        }
        checkNoFailures()
      }

  @Test
  fun `the winner that applied the loser's base deletes the former files only through its own verified fold`() =
      runWorld(2, datasetIds = listOf(listOf(LOWEST), listOf(MIDDLE))) {
        val scene = Scene(this)
        val (winner, loser) = devices
        devices.forEach { it.tuning.thresholds = QUIET_THRESHOLDS }
        raceToCreate(heldAtRetain = 0)
        run(loser) { backUpNow() }
        scene.add(loser, 9_000, 9)
        run(loser) { backUpNow() }
        run(winner) { backUpNow() }
        scene.advance(2.minutes)
        val fromSeq = drive.audit.size
        val gate = loser.suspendAt(SyncCheckpoint.AfterCleanupDelete, 1)

        loser.foreground()
        loser.advance(1.minutes)
        loser.foreground()
        loser.advanceUntilHeld(gate)
        assertEquals(datasetId(LOWEST), loser.session.dataset.id, "the loser converged")
        val loserBase = drive.baseOf(loser.index, fromSeq)
        val formerListed =
            drive.files.keys.filter {
              drive.propertiesById.getValue(it).datasetId == datasetId(MIDDLE)
            }
        assertTrue(
            formerListed.isNotEmpty(),
            "former files are still on Drive while the loser is held",
        )
        assertTrue(
            formerListed.all { it in drive.manifestOf(loserBase) },
            "the loser's base names them",
        )

        run(winner) { backUpNow() }
        scene.advance(2.minutes)
        assertTrue(
            drive.deletedFrom(fromSeq).any { it.device == winner.index && it.id in formerListed },
            "the winner deleted former files through its own base",
        )
        gate.release()
        scene.advance(2.minutes)
        scene.convergeAll()

        scene.check()
        drive.assertFormerFilesDeletedByTheWinner(
            datasetId(MIDDLE),
            datasetId(LOWEST),
            onlyWinnerBases = true,
        )
        scene.assertConverged()
        checkNoFailures()
      }

  private fun race(ids: List<String>, heldAtRetain: Int) =
      runWorld(2, datasetIds = ids.map { listOf(it) }) {
        val scene = Scene(this)
        raceToCreate(heldAtRetain = heldAtRetain)
        assertEquals(
            ids.map { datasetId(it) },
            devices.map { it.session.dataset.id },
            "each device created its own dataset",
        )
        val former = devices.map { it.session.dataset.id }.first { it != datasetId(LOWEST) }

        scene.convergeAll()

        assertEquals(mapOf(0 to datasetId(LOWEST), 1 to datasetId(LOWEST)), datasetIdsOpen())
        devices.forEach {
          assertEquals(2, it.liveMovimientos().size, "device ${it.index} holds the union")
          assertEquals(datasetId(LOWEST), it.retainedDataset()?.id)
        }
        assertTrue(devices.all { it.datasetIds.issued.size == 1 })
        scene.check()
        drive.assertFormerFilesDeletedByTheWinner(former, datasetId(LOWEST))
        scene.assertConverged()
        checkNoFailures()
      }
}
