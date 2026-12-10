package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Plays seeded worlds of two or three devices against the production sync code and one fake Drive,
 * and checks the multi-device invariants after each settles. The number of seeds is
 * `-Ptallybook.simWorldSeeds` (15 by default, 200 at the stage exit); `-Ptallybook.simWorldSeed=S`
 * replays one. A failing seed prints its report, which names the command that replays it alone.
 */
class WorldSimulationTest {
  @Test
  fun `every seeded world keeps the invariants`() {
    val failed = sweep.filter { it.failure != null }
    if (sweep.size == 1) {
      val only = sweep.single()
      System.err.println(
          only.failure?.let { only.report() + "\n" + it.stackTraceToString() } ?: only.log
      )
    }

    if (failed.isNotEmpty()) fail(failed.joinToString("\n\n") { it.report() })
  }

  @Test
  fun `the seeds together reach every repair, step kind and protocol situation`() {
    if (sweep.size < COVERAGE_MIN_SEEDS) return
    val facts = sweep.map { it.facts }

    assertEquals(
        RepairKind.entries.toSet(),
        facts.flatMapTo(mutableSetOf()) { it.repairs },
        "Some repair was never hit: ${facts.map { it.repairs }}",
    )
    val kinds = facts.flatMapTo(mutableSetOf()) { it.kinds }
    assertEquals(emptySet(), STEP_KINDS - kinds, "A step kind was never generated")
    assertTrue(facts.any { it.devicesThatCompacted >= 2 }, "No seed compacted on two devices")
    assertTrue(
        facts.any { it.watchedChanges > 0 },
        "No seed interleaved an upload with a cleanup",
    )
    assertTrue(
        facts.any { SyncCheckpoint.AfterApply in it.kills },
        "No seed killed a device at AfterApply",
    )
    assertTrue(facts.any { it.foreignBaseApplied }, "No seed applied a foreign base")
    assertTrue(facts.any { it.staleConfirms > 0 }, "No seed confirmed a stale occurrence")
    assertTrue(facts.any { it.skewBeyondTolerance }, "No seed ran a clock beyond 10 minutes")
    assertTrue(facts.any { it.erasures > 0 }, "No seed erased an account")
    assertTrue(facts.any { it.erasuresKilled > 0 }, "No erasure was interrupted by a death")
    assertTrue(facts.any { it.reactions > 0 }, "No device reacted to another device's erase")
    assertTrue(facts.any { it.freshStarts > 0 }, "No device signed in again after an erase")
    assertTrue(facts.any { it.acknowledged > 0 }, "No notice was acknowledged")
    assertTrue(facts.any { it.offlineAcrossErase > 0 }, "No device was offline across an erase")
    val raced = sweep.mapNotNull { it.scenario.setup.race?.lowerOn }.toSet()
    assertEquals(setOf(0, 1), raced, "A race was not played in each direction")
  }

  @Test
  fun `a world seed replays byte for byte`() {
    REPLAY_SEEDS.forEach { seed ->
      val first = playWorld(WorldScenario.generate(seed))
      val again = playWorld(WorldScenario.generate(seed))

      assertEquals(null, first.failure, first.report())
      assertEquals(first.log, again.log, "seed $seed")
      assertEquals(first.driveHistory, again.driveHistory, "seed $seed")
      assertEquals(first.datasetIds, again.datasetIds, "seed $seed")
      assertEquals(first.hashes, again.hashes, "seed $seed")
      assertEquals(first.facts.summary(), again.facts.summary(), "seed $seed")
      assertTrue(first.driveHistory.isNotEmpty(), "seed $seed uploaded nothing")
    }
  }

  @Test
  fun `a generated scenario is a plain list that every seed builds the same way`() {
    (1L..GENERATED_SEEDS).forEach { seed ->
      val scenario = WorldScenario.generate(seed)
      val again = WorldScenario.generate(seed)
      val setup = scenario.setup

      assertEquals(scenario.listing(), again.listing(), "seed $seed")
      assertEquals(if (seed % 3 == 2L) 3 else 2, setup.deviceCount, "seed $seed")
      assertEquals(seed % 4 == 3L, setup.race != null, "seed $seed")
      val probes = scenario.steps.filterIsInstance<WorldStep.RepairProbe>()
      assertEquals(1, probes.size, "seed $seed")
      assertEquals(RepairKind.entries[(seed % 5).toInt()], probes.single().repair, "seed $seed")
      assertEquals(
          if (seed % 4 == 1L) 1 else 0,
          scenario.steps.count { it is WorldStep.StaleConfirmProbe },
          "seed $seed",
      )
      assertEquals(
          setup.joiners.toList(),
          scenario.steps.filterIsInstance<WorldStep.Join>().map { it.device }.sorted(),
          "seed $seed",
      )
      val joinedAt =
          scenario.steps
              .withIndex()
              .filter { it.value is WorldStep.Join }
              .associate { (it.value as WorldStep.Join).device to it.index }
      scenario.steps.withIndex().forEach { (index, step) ->
        val first = joinedAt[step.device]
        assertTrue(
            first == null || index >= first,
            "seed $seed: #$index ${step.kind} runs on device ${step.device} before it joins",
        )
      }
    }
  }

  @Test
  fun `a failing world reports its seed, its step list and its log`() {
    val steps = listOf(WorldStep.Add(0, 100, 1, 0, 0), WorldStep.Wait(0, 1.minutes))
    val setup = WorldSetup(2, Association.Seeds, 0, null, ChecksumMode.Md5AndSize, 2)
    val scenario = WorldScenario(BROKEN_SEED, setup, listOf(WorldStep.Join(1, 0, null)) + steps)

    val played = playWorld(scenario) { drive.loseCurrentFiles() }

    assertTrue(played.failure != null, "Losing Drive's files went unnoticed")
    val report = played.report()
    assertTrue("seed=$BROKEN_SEED" in report, report)
    assertTrue("-Ptallybook.simWorldSeed=$BROKEN_SEED" in report, report)
    assertTrue("#1 Add(" in report, report)
    assertTrue("step #1 Add" in report, report)
  }

  @Test
  fun `a kill of either device at every checkpoint of the cycle resumes without losing a row`() {
    val played =
        listOf(0, 1).flatMap { device ->
          CYCLE_POINTS.map { point -> Triple(device, point, playWorld(cycleKill(device, point))) }
        }

    played.forEach { (device, point, world) ->
      assertEquals(null, world.failure, world.report())
      assertTrue(point in world.facts.kills, "device $device never reached $point")
    }
  }

  @Test
  fun `a kill at every step of the join resumes into the joined dataset`() {
    val points =
        AssociationSteps.JOIN.map { SyncCheckpoint.AssociationStep(it) } +
            listOf(SyncCheckpoint.AfterApplyFetch, SyncCheckpoint.AfterApply)
    val played = points.map { it to playWorld(joinKill(it)) }

    played.forEach { (point, world) ->
      assertEquals(null, world.failure, world.report())
      assertTrue(point in world.facts.kills, "the join never reached $point")
    }
  }

  @Test
  fun `a kill at every step of the convergence resumes onto the lower dataset`() {
    val played =
        listOf(0, 1).flatMap { lowerOn ->
          AssociationSteps.CONVERGE.map { step ->
            Triple(lowerOn, step, playWorld(convergenceKill(lowerOn, step)))
          }
        }

    played.forEach { (lowerOn, step, world) ->
      assertEquals(null, world.failure, world.report())
      assertTrue(
          SyncCheckpoint.AssociationStep(step) in world.facts.kills,
          "the convergence with the lower ID on device $lowerOn never reached step $step",
      )
    }
  }

  private companion object {
    const val DEFAULT_SEEDS = 15L
    const val COVERAGE_MIN_SEEDS = 15
    const val GENERATED_SEEDS = 60L
    const val BROKEN_SEED = 4_242L
    val REPLAY_SEEDS = listOf(7L, 12L)

    /** Every kind of [WorldStep] the generator can emit. */
    val STEP_KINDS =
        setOf(
            "Add",
            "Edit",
            "Delete",
            "Undo",
            "AddTag",
            "RenameTag",
            "DeleteTag",
            "AddCuenta",
            "ArchiveCuenta",
            "DeleteCuenta",
            "RefuseCuentaChange",
            "AddPresupuesto",
            "EditPresupuesto",
            "DeletePresupuesto",
            "SetMonedaPrincipal",
            "AddRecurrencia",
            "ConfirmOccurrence",
            "Wait",
            "Offline",
            "ClockOffset",
            "Foreground",
            "Background",
            "BackUpNow",
            "ProcessDeath",
            "ArmKill",
            "FailNext",
            "Chaos",
            "Lag",
            "DriveFull",
            "Thresholds",
            "Interleave",
            "RepairProbe",
            "StaleConfirmProbe",
            "Join",
            "EraseAccount",
            "FreshStart",
            "GoOffline",
            "GoOnline",
            "AcknowledgeNotice",
        )

    val sweep: List<WorldPlaythrough> by lazy {
      seeds().map { playWorld(WorldScenario.generate(it)) }
    }

    fun seeds(): List<Long> =
        System.getProperty("tallybook.simWorldSeed")?.toLongOrNull()?.let { listOf(it) }
            ?: (1L..(System.getProperty("tallybook.simWorldSeeds")?.toLongOrNull()
                        ?: DEFAULT_SEEDS))
                .toList()

    val CYCLE_POINTS =
        listOf(
            SyncCheckpoint.AfterStage,
            SyncCheckpoint.AfterCreate,
            SyncCheckpoint.AfterAcknowledge,
            SyncCheckpoint.AfterStagedDelete,
            SyncCheckpoint.AfterCleanupDelete,
            SyncCheckpoint.AfterApplyFetch,
            SyncCheckpoint.AfterApply,
        )

    val SETUP =
        WorldSetup(
            deviceCount = 2,
            association = Association.Seeds,
            guestMovimientos = 0,
            race = null,
            checksums = ChecksumMode.Md5AndSize,
            changeCount = 2,
        )

    fun gasto(device: Int, minor: Long) = WorldStep.Add(device, minor, 3, 0, 0)

    /** Device 1 joins, both write concurrently, and the killed one meets [point] along the way. */
    fun cycleKill(device: Int, point: SyncCheckpoint): WorldScenario {
      val other = 1 - device
      val steps = buildList {
        add(WorldStep.Join(1, 1, null))
        add(gasto(0, 1_000))
        add(gasto(1, 2_000))
        add(WorldStep.ArmKill(device, KillPlan(point, 1)))
        if (point == SyncCheckpoint.AfterStagedDelete) {
          add(WorldStep.FailNext(device, DriveOp.Create, DriveFault.CorruptUpload))
        }
        repeat(3) {
          add(gasto(device, 3_000L + it))
          add(WorldStep.Wait(device, 10.seconds))
          add(WorldStep.BackUpNow(device))
          add(gasto(other, 4_000L + it))
          add(WorldStep.Wait(other, 8.minutes))
          add(WorldStep.BackUpNow(other))
          add(WorldStep.Foreground(device))
          add(WorldStep.Wait(device, 8.minutes))
        }
      }
      return WorldScenario(CYCLE_SEED, SETUP, steps)
    }

    fun joinKill(point: SyncCheckpoint): WorldScenario {
      val steps =
          listOf<WorldStep>(
              gasto(0, 1_000),
              WorldStep.Join(1, 2, KillPlan(point, 1)),
              gasto(0, 2_000),
              WorldStep.Wait(0, 8.minutes),
              gasto(1, 3_000),
              WorldStep.Wait(1, 8.minutes),
              WorldStep.Foreground(0),
              WorldStep.Wait(0, 8.minutes),
          )
      return WorldScenario(JOIN_SEED, SETUP, steps)
    }

    fun convergenceKill(lowerOn: Int, step: Int): WorldScenario {
      val race =
          AssociationRace(
              lowerOn,
              guestMovimientos = 1,
              kill = WorldKill(1 - lowerOn, KillPlan(SyncCheckpoint.AssociationStep(step), 1)),
          )
      val steps =
          listOf<WorldStep>(
              gasto(0, 1_000),
              gasto(1, 2_000),
              WorldStep.Wait(0, 8.minutes),
              WorldStep.Foreground(1),
              WorldStep.Wait(1, 8.minutes),
          )
      return WorldScenario(RACE_SEED, SETUP.copy(race = race), steps)
    }

    const val CYCLE_SEED = 91L
    const val JOIN_SEED = 92L
    const val RACE_SEED = 93L
  }
}
