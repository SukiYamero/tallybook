package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How the device's Google dataset comes to exist. */
internal enum class Association {
  /** The guest holds data, which `DatasetAssociation.move` carries into the Google dataset. */
  Move,

  /** The guest holds nothing but seeds: `createFromSeeds`. */
  Seeds,
}

/** What a scenario fixes before its first step. */
internal data class Setup(
    val association: Association,
    val guestMovimientos: Int,
    val guestEtiquetas: Int,
    val checksums: ChecksumMode,
    val createLag: Int,
    val deleteLag: Int,
    val changeCount: Int,
    val sendsDate: Boolean,
)

/**
 * One thing that happens to the device. Every random choice is baked in at generation, so a
 * scenario prints as a list and replays exactly; a `pick` selects among what exists when the step
 * runs.
 */
internal sealed interface SimStep {
  data class Add(val minor: Long, val dayOfMonth: Int, val tagPick: Int) : SimStep

  data class Edit(val pick: Int, val minor: Long, val tagPick: Int) : SimStep

  data class Delete(val pick: Int) : SimStep

  data object Undo : SimStep

  data class AddTag(val label: Int) : SimStep

  data class RenameTag(val pick: Int, val label: Int) : SimStep

  data class DeleteTag(val pick: Int) : SimStep

  data class SetMonedaPrincipal(val pick: Int) : SimStep

  data class AddCuenta(val monedaPick: Int) : SimStep

  data class ChangeCuentaMoneda(val pick: Int, val monedaPick: Int) : SimStep

  data class Wait(val duration: Duration) : SimStep

  data class Offline(val duration: Duration) : SimStep

  /** The device clock reads Google's time plus [offset]; zero puts it right again. */
  data class ClockOffset(val offset: Duration) : SimStep

  data object Foreground : SimStep

  data object Background : SimStep

  data object BackUpNow : SimStep

  /** The process dies between two steps, with no checkpoint involved. */
  data object ProcessDeath : SimStep

  data class ArmKill(val plan: KillPlan) : SimStep

  data class FailNext(val op: DriveOp, val fault: DriveFault) : SimStep

  data class Chaos(val rate: Double) : SimStep

  data class Lag(val create: Int, val delete: Int) : SimStep

  data class DriveFull(val full: Boolean) : SimStep

  data class Thresholds(val changeCount: Int) : SimStep

  /**
   * The person erases the account's data (the world is made calm first, so the erase completes) and
   * starts again with the same account on a new dataset.
   */
  data object EraseAndStartFresh : SimStep
}

internal class Scenario(val seed: Long, val setup: Setup, val steps: List<SimStep>) {
  override fun toString(): String = "Scenario(seed=$seed, $setup, ${steps.size} steps)"

  companion object {
    private const val MIN_STEPS = 40
    private const val STEP_SPREAD = 50
    private const val OPENING_ADDS = 3

    fun generate(seed: Long): Scenario {
      val random = Random(seed)
      val setup =
          Setup(
              association = if (random.nextInt(3) == 0) Association.Seeds else Association.Move,
              guestMovimientos = random.nextInt(0, 6),
              guestEtiquetas = random.nextInt(0, 3),
              checksums = ChecksumMode.entries[random.nextInt(ChecksumMode.entries.size)],
              createLag = random.nextInt(0, 4),
              deleteLag = random.nextInt(0, 4),
              changeCount = random.nextInt(2, 6),
              sendsDate = true,
          )
      val count = MIN_STEPS + random.nextInt(STEP_SPREAD)
      val opening =
          List(OPENING_ADDS) {
            SimStep.Add(random.nextLong(1, 500_000), random.nextInt(1, 28), random.nextInt())
          }
      return Scenario(seed, setup, opening + List(count) { randomStep(random) })
    }

    private val killPoints =
        listOf(
            SyncCheckpoint.AfterStage,
            SyncCheckpoint.AfterCreate,
            SyncCheckpoint.AfterAcknowledge,
            SyncCheckpoint.AfterStagedDelete,
            SyncCheckpoint.AfterCleanupDelete,
        )

    private val waits = listOf(2.seconds, 10.seconds, 40.seconds, 3.minutes, 7.minutes, 25.minutes)

    private val faultOps = DriveOp.entries

    private val plainFaults =
        listOf(
            DriveFault.Fail(GoogleApiError.Transient),
            DriveFault.Fail(GoogleApiError.Unauthorized),
            DriveFault.Fail(GoogleApiError.Network),
            DriveFault.Fail(GoogleApiError.RateLimited),
        )

    private val createFaults =
        plainFaults +
            listOf(
                DriveFault.TimeoutAfterEffect,
                DriveFault.TimeoutAfterEffect,
                DriveFault.CorruptUpload,
                DriveFault.CorruptUpload,
                DriveFault.Fail(GoogleApiError.StorageFull),
            )

    private val deleteFaults = plainFaults + DriveFault.TimeoutAfterEffect

    private fun faultFor(op: DriveOp, random: Random): DriveFault {
      val pool =
          when (op) {
            DriveOp.Create -> createFaults
            DriveOp.Delete -> deleteFaults
            else -> plainFaults
          }
      return pool[random.nextInt(pool.size)]
    }

    private val clockOffsets =
        listOf(
            Duration.ZERO,
            Duration.ZERO,
            Duration.ZERO,
            90.seconds,
            (-3).minutes,
            9.minutes,
            25.minutes,
            (-2).hours,
        )

    @Suppress("CyclomaticComplexMethod", "MagicNumber")
    private fun randomStep(random: Random): SimStep =
        when (random.nextInt(100)) {
          in 0..17 ->
              SimStep.Add(random.nextLong(1, 500_000), random.nextInt(1, 28), random.nextInt())
          in 18..27 -> SimStep.Edit(random.nextInt(), random.nextLong(1, 500_000), random.nextInt())
          in 28..33 -> SimStep.Delete(random.nextInt())
          in 34..37 -> SimStep.Undo
          in 38..40 -> SimStep.AddTag(random.nextInt(1000))
          in 41..42 -> SimStep.RenameTag(random.nextInt(), random.nextInt(1000))
          43 -> SimStep.DeleteTag(random.nextInt())
          44 -> SimStep.SetMonedaPrincipal(random.nextInt())
          45 -> SimStep.AddCuenta(random.nextInt())
          46 -> SimStep.ChangeCuentaMoneda(random.nextInt(), random.nextInt())
          in 47..64 -> SimStep.Wait(waits[random.nextInt(waits.size)])
          in 65..67 -> SimStep.Offline(waits[random.nextInt(waits.size)])
          in 68..70 -> SimStep.ClockOffset(clockOffsets[random.nextInt(clockOffsets.size)])
          71 -> SimStep.Foreground
          in 72..73 -> SimStep.Background
          in 74..77 -> SimStep.BackUpNow
          78 -> SimStep.ProcessDeath
          in 79..85 ->
              SimStep.ArmKill(
                  KillPlan(killPoints[random.nextInt(killPoints.size)], random.nextInt(1, 4))
              )
          in 86..89 -> {
            val op = faultOps[random.nextInt(faultOps.size)]
            SimStep.FailNext(op, faultFor(op, random))
          }
          in 90..91 -> SimStep.Chaos(if (random.nextBoolean()) 0.0 else 0.12)
          in 92..94 -> SimStep.Lag(random.nextInt(0, 4), random.nextInt(0, 4))
          95 -> SimStep.DriveFull(random.nextBoolean())
          in 96..98 -> SimStep.Thresholds(random.nextInt(2, 6))
          else -> SimStep.EraseAndStartFresh
        }
  }
}
