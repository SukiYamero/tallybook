package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Scenario 1, the case the parent review asked for: a change another device uploads between a
 * compactor's listing and its cleanup is never deleted by that compaction, whichever step the
 * compactor is at, and goes only through a later compaction whose manifest names it.
 */
class DirectedWorldTest {
  @Test
  fun `a change uploaded while the compaction base is staged survives its cleanup`() =
      foreignChange(CompactionWindow.Held(SyncCheckpoint.AfterStage, 1))

  @Test
  fun `a change uploaded after the compaction base is created survives its cleanup`() =
      foreignChange(CompactionWindow.Held(SyncCheckpoint.AfterCreate, 1))

  @Test
  fun `a change uploaded after the compaction base is acknowledged survives its cleanup`() =
      foreignChange(CompactionWindow.Held(SyncCheckpoint.AfterAcknowledge, 1))

  @Test
  fun `a change uploaded after the first cleanup delete survives the rest of the cleanup`() =
      foreignChange(CompactionWindow.Held(SyncCheckpoint.AfterCleanupDelete, 1))

  @Test
  fun `a change uploaded after the publish that precedes the compaction is applied before it`() =
      foreignChange(
          CompactionWindow.Held(SyncCheckpoint.AfterAcknowledge, 1, publishesFirst = true),
          watched = false,
      )

  @Test
  fun `a change uploaded before the fold is downloaded is outside the fold and the cleanup`() =
      foreignChange(CompactionWindow.OnCall(DriveOp.Download, 1))

  @Test
  fun `a change uploaded before the cleanup re-reads the base is outside the cleanup`() =
      foreignChange(CompactionWindow.OnCall(DriveOp.Metadata, 1))

  @Test
  fun `a cleanup set with a file the other device already deleted counts the 404 as done`() =
      foreignChange(
          CompactionWindow.Held(SyncCheckpoint.AfterAcknowledge, 1),
          alreadyDeletedByOther = true,
      )

  @Test
  fun `a foreign change scenario replays byte for byte`() {
    val windows =
        listOf(
            CompactionWindow.Held(SyncCheckpoint.AfterAcknowledge, 1),
            CompactionWindow.OnCall(DriveOp.Download, 1),
        )
    windows.forEach { window ->
      assertEquals(playForeignChange(window), playForeignChange(window), "window $window")
    }
  }

  private fun foreignChange(
      window: CompactionWindow,
      watched: Boolean = true,
      alreadyDeletedByOther: Boolean = false,
  ) {
    playForeignChange(window, watched, alreadyDeletedByOther)
  }

  /** What a replay of a world must repeat: its log, Drive's history and every device's hash. */
  private data class Replay(val log: String, val driveHistory: String, val hashes: List<String>)

  private fun playForeignChange(
      window: CompactionWindow,
      watched: Boolean = true,
      alreadyDeletedByOther: Boolean = false,
  ): Replay =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val run = scene.compactWhileOtherUploads(window, alreadyDeletedByOther)
        val (compactor, other) = devices
        val foreign = run.foreign
        if (watched) scene.invariants.watchForeignChange(foreign.file, compactor.index, run.fromSeq)

        if (!watched) {
          assertEquals(null, run.base, "an unapplied change in the listing defers the compaction")
          assertTrue(drive.hasFile(foreign.file))
          assertTrue(drive.deletedFrom(run.fromSeq).none { it.id == foreign.file })
        }
        if (watched) {
          assertTrue(drive.hasFile(foreign.file), "the foreign change is still in Drive")
          assertNotNull(run.base, "the compaction completed its base")
          assertFalse(foreign.file in drive.manifestOf(checkNotNull(run.base)))
          drive.assertDeletedExactlyThePlan(run)
          if (alreadyDeletedByOther) {
            val base = checkNotNull(run.base)
            val plan = drive.manifestOf(base) - base.properties.supersedes.toSet()
            assertTrue(
                (plan intersect run.deletedByOther).isNotEmpty(),
                "the other device deleted files of the compactor's plan",
            )
          }
          assertEquals(
              emptyList(),
              drive.deletedFrom(run.fromSeq).filter { it.id == foreign.file },
              "nothing deleted the foreign change",
          )
        }

        scene.advance(2.minutes)
        run(compactor) { backUpNow() }
        run(other) { backUpNow() }
        devices.forEach {
          assertEquals(7_000L, it.liveMovimientos()[foreign.movimiento], "device ${it.index}")
        }
        scene.assertConverged()
        if (watched) {
          assertTrue(drive.hasFile(foreign.file), "no compaction named it yet, so it stays")
        }

        compactor.tuning.thresholds = EAGER_THRESHOLDS
        repeat(2) {
          scene.add(compactor, 8_000L + it, 21 + it)
          run(compactor) { backUpNow() }
          scene.advance(1.minutes)
        }
        settleToIdle("the later compaction")

        val deletions =
            drive.audit.filterIsInstance<DriveEvent.Deleted>().filter { it.id == foreign.file }
        assertTrue(deletions.isNotEmpty(), "a later compaction removed the change")
        deletions.forEach { delete ->
          val evidence = assertNotNull(delete.evidence)
          val cover =
              checkNotNull(
                  drive.audit.filterIsInstance<DriveEvent.Created>().firstOrNull {
                    it.id == evidence.verifiedBase
                  }
              )
          assertTrue(foreign.file in evidence.manifest, "the manifest names ${foreign.file}")
          assertTrue(foreign.file in drive.manifestOf(cover), "Drive's base names it too")
          assertTrue(
              cover.seq >
                  drive.audit
                      .filterIsInstance<DriveEvent.Created>()
                      .first { it.id == foreign.file }
                      .seq,
              "the base that deleted it was written after it",
          )
        }
        scene.check()
        checkNoFailures()
        Replay(log.text(), driveHistory(), localHashes())
      }
}
