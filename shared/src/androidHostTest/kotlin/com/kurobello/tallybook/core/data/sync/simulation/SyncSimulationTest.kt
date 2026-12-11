package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Plays seeded scenarios of one device against the production sync code and a [FakeDrive] with
 * faults, and checks the invariants of the backup README after each one settles. The number of
 * seeds is `-Ptallybook.simSeeds` (20 by default, 200 at a stage exit); a failing seed prints its
 * report, which names the command that replays it alone.
 */
class SyncSimulationTest {
  @Test
  fun `every seeded scenario keeps the invariants`() {
    val seeds = seeds()
    val played = seeds.map { play(Scenario.generate(it)) }

    val failed = played.filter { it.failure != null }
    if (failed.isNotEmpty()) fail(failed.joinToString("\n\n") { it.report() })
    if (seeds.size >= COVERAGE_MIN_SEEDS) {
      assertTrue(played.sumOf { it.compactions } > 0, "No seed ever compacted")
      assertTrue(played.sumOf { it.faults } > 0, "No seed ever met a Drive fault")
      assertTrue(played.any { it.kills.isNotEmpty() }, "No seed ever killed the device")
      assertTrue(
          played.count { it.erases > 0 } >= seeds.size / MIN_ERASING_SHARE,
          "Too few seeds erased the account: ${played.count { it.erases > 0 }} of ${seeds.size}",
      )
    }
  }

  @Test
  fun `a seed replays exactly`() {
    val first = play(Scenario.generate(REPLAY_SEED))
    val again = play(Scenario.generate(REPLAY_SEED))

    assertEquals(null, first.failure, first.report())
    assertEquals(first.log, again.log)
    assertEquals(first.summary, again.summary)
  }

  @Test
  fun `a failing scenario reports its seed and its step log`() {
    val steps = listOf(SimStep.Add(100, 1, 0), SimStep.Wait(1.minutes))
    val played = play(Scenario(BROKEN_SEED, SETUP, steps)) { drive -> drive.loseCurrentFiles() }

    assertTrue(played.failure != null, "Losing Drive's files went unnoticed")
    val report = played.report()
    assertTrue("seed=$BROKEN_SEED" in report, report)
    assertTrue("step #0 Add" in report, report)
    assertTrue("-Ptallybook.simSeed=$BROKEN_SEED" in report, report)
  }

  @Test
  fun `a kill at every checkpoint of the protocol resumes without losing a row`() {
    val killed = DIRECTED.map { (point, steps) ->
      point to play(Scenario(DIRECTED_SEED, SETUP, steps))
    }

    killed.forEach { (point, played) ->
      assertEquals(null, played.failure, played.report())
      assertTrue(point in played.kills, "$point was never reached: ${played.kills}")
    }
  }

  @Test
  fun `the guest data of a move reaches Drive through the association path`() {
    val played =
        play(
            Scenario(
                DIRECTED_SEED,
                SETUP.copy(guestMovimientos = 3),
                listOf(SimStep.Wait(10.minutes)),
            )
        )

    assertEquals(null, played.failure, played.report())
    assertTrue("associated by move" in played.log, played.log)
  }

  /**
   * Seed 501 of the 1500-seed run, minimized. A row published while the clock ran 9 minutes ahead
   * (inside the tolerance) and edited again while it ran 25 minutes ahead (blocked) is restamped
   * once the clock is right. The restamp must land above the published stamp; below it, the newer
   * edit loses the merge, Drive restores the stale value and every compaction ends in "Couldn't
   * verify the backup".
   */
  @Test
  fun `an edit made while the clock was far ahead still beats the version published at nine minutes`() {
    val steps =
        listOf(
            SimStep.Add(1_000, 3, 0),
            SimStep.BackUpNow,
            SimStep.ClockOffset(9.minutes),
            SimStep.Edit(0, 2_000, 0),
            SimStep.BackUpNow,
            SimStep.ClockOffset(25.minutes),
            SimStep.Edit(0, 3_000, 0),
            SimStep.ClockOffset(Duration.ZERO),
            SimStep.BackUpNow,
        )

    val played = play(Scenario(CLOCK_SEED, SETUP, steps))

    assertEquals(null, played.failure, played.report())
  }

  private fun seeds(): List<Long> =
      System.getProperty("tallybook.simSeed")?.toLongOrNull()?.let { listOf(it) }
          ?: (1L..(System.getProperty("tallybook.simSeeds")?.toLongOrNull() ?: DEFAULT_SEEDS))
              .toList()

  private companion object {
    const val DEFAULT_SEEDS = 20L
    const val COVERAGE_MIN_SEEDS = 20

    /** At least one seed in this many erases the account and starts fresh. */
    const val MIN_ERASING_SHARE = 10
    const val REPLAY_SEED = 7L
    const val BROKEN_SEED = 4_242L
    const val DIRECTED_SEED = 99L
    const val CLOCK_SEED = 501L

    val SETUP =
        Setup(
            association = Association.Move,
            guestMovimientos = 2,
            guestEtiquetas = 1,
            checksums = ChecksumMode.Md5AndSize,
            createLag = 0,
            deleteLag = 0,
            changeCount = 2,
            sendsDate = true,
        )

    private val edits =
        listOf(SimStep.Add(1_000, 3, 0), SimStep.Add(2_000, 4, 1), SimStep.Add(3_000, 5, 2))

    private val spaced = edits.flatMap { listOf(it, SimStep.Wait(7.minutes)) } + SimStep.BackUpNow

    val DIRECTED: List<Pair<SyncCheckpoint, List<SimStep>>> =
        listOf(
            SyncCheckpoint.AfterStage to
                listOf(SimStep.ArmKill(KillPlan(SyncCheckpoint.AfterStage, 1))) + spaced,
            SyncCheckpoint.AfterCreate to
                listOf(SimStep.ArmKill(KillPlan(SyncCheckpoint.AfterCreate, 2))) + spaced,
            SyncCheckpoint.AfterAcknowledge to
                listOf(SimStep.ArmKill(KillPlan(SyncCheckpoint.AfterAcknowledge, 2))) + spaced,
            SyncCheckpoint.AfterCleanupDelete to
                listOf(
                    SimStep.Thresholds(2),
                    SimStep.BackUpNow,
                    SimStep.ArmKill(KillPlan(SyncCheckpoint.AfterCleanupDelete, 1)),
                ) + spaced,
            SyncCheckpoint.AfterStagedDelete to
                listOf(
                    SimStep.BackUpNow,
                    SimStep.ArmKill(KillPlan(SyncCheckpoint.AfterStagedDelete, 1)),
                    SimStep.FailNext(DriveOp.Create, DriveFault.CorruptUpload),
                    SimStep.Add(500, 6, 0),
                    SimStep.BackUpNow,
                    SimStep.Wait(10.seconds),
                    SimStep.BackUpNow,
                    SimStep.Wait(10.seconds),
                ),
        )
  }
}
