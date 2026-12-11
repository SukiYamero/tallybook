package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The dataset IDs of a race: the device that holds [LOWER_DATASET] keeps its dataset. */
internal const val LOWER_DATASET = "a0a0a0a0-0000"
internal const val HIGHER_DATASET = "b0b0b0b0-0000"

/** A kill plan aimed at one device. */
internal data class WorldKill(val device: Int, val plan: KillPlan) {
  override fun toString(): String = "d$device $plan"
}

/**
 * Two devices that inspect an empty Drive and both create a dataset before either uploads. The
 * device [lowerOn] holds the lower ID, so the other one converges onto it; [kill] stops the loser
 * at one step of that convergence.
 */
internal data class AssociationRace(
    val lowerOn: Int,
    val guestMovimientos: Int,
    val kill: WorldKill?,
) {
  val loser: Int
    get() = 1 - lowerOn

  /** The dataset IDs each device creates, in the order [SimWorld] hands them out. */
  val datasetIds: List<List<String>>
    get() =
        if (lowerOn == 0) listOf(listOf(LOWER_DATASET), listOf(HIGHER_DATASET))
        else listOf(listOf(HIGHER_DATASET), listOf(LOWER_DATASET))
}

/** What a world fixes before its first step. */
internal data class WorldSetup(
    val deviceCount: Int,
    val association: Association,
    val guestMovimientos: Int,
    val race: AssociationRace?,
    val checksums: ChecksumMode,
    val changeCount: Int,
) {
  /** The device indexes that join an existing dataset rather than create one. */
  val joiners: IntRange
    get() = (if (race != null) 2 else 1) until deviceCount
}

/** The five repairs a [WorldStep.RepairProbe] builds the two-device conditions for. */
internal enum class RepairKind {
  /** A deletes a cuenta while B, offline, writes a movimiento and a transferencia to it. */
  DeletedCuenta,

  /** A deletes a custom categoria while B uses it and budgets it. */
  DeletedCategoria,

  /** A deletes a tag while B links it. */
  DeletedEtiqueta,

  /** Both create a budget for the same `(categoria, moneda)`. */
  DuplicatePresupuesto,

  /** A and B each archive or delete a different one of the last two cuentas. */
  LastCuentas,
}

/**
 * One thing that happens to one device of a world. Every random choice is baked in at generation,
 * so a scenario prints as a list and replays exactly; a `pick` selects among what the device holds
 * when the step runs.
 */
internal sealed interface WorldStep {
  val device: Int

  val kind: String
    get() = this::class.simpleName.orEmpty()

  data class Add(
      override val device: Int,
      val minor: Long,
      val dayOfMonth: Int,
      val tagPick: Int,
      val cuentaPick: Int,
  ) : WorldStep

  data class Edit(override val device: Int, val pick: Int, val minor: Long, val tagPick: Int) :
      WorldStep

  data class Delete(override val device: Int, val pick: Int) : WorldStep

  data class Undo(override val device: Int) : WorldStep

  data class AddTag(override val device: Int, val label: Int) : WorldStep

  data class RenameTag(override val device: Int, val pick: Int, val label: Int) : WorldStep

  data class DeleteTag(override val device: Int, val pick: Int) : WorldStep

  data class AddCuenta(override val device: Int, val monedaPick: Int) : WorldStep

  data class ArchiveCuenta(override val device: Int, val pick: Int, val archived: Boolean) :
      WorldStep

  data class DeleteCuenta(override val device: Int, val pick: Int) : WorldStep

  /** Changing a cuenta's currency is refused in a Google dataset; the step asserts it. */
  data class RefuseCuentaChange(override val device: Int, val pick: Int, val monedaPick: Int) :
      WorldStep

  data class AddPresupuesto(
      override val device: Int,
      val categoriaPick: Int,
      val monedaPick: Int,
      val minor: Long,
  ) : WorldStep

  data class EditPresupuesto(override val device: Int, val pick: Int, val minor: Long) : WorldStep

  data class DeletePresupuesto(override val device: Int, val pick: Int) : WorldStep

  data class SetMonedaPrincipal(override val device: Int, val pick: Int) : WorldStep

  data class AddRecurrencia(override val device: Int, val minor: Long, val frecuenciaPick: Int) :
      WorldStep

  /** Confirms the pending occurrence of a recurrencia; two devices may confirm the same one. */
  data class ConfirmOccurrence(override val device: Int, val pick: Int, val minor: Long) : WorldStep

  /**
   * The composite step that builds a stale confirm between [device] and [other]: [other], offline,
   * confirms an occurrence that [device] already confirmed, and the two reconnect.
   */
  data class StaleConfirmProbe(override val device: Int, val other: Int, val minor: Long) :
      WorldStep

  /** Lets time pass for the whole world; [device] is only the one the step is attributed to. */
  data class Wait(override val device: Int, val duration: Duration) : WorldStep

  data class Offline(override val device: Int, val duration: Duration) : WorldStep

  /** The device clock reads Google's time plus [offset]; zero puts it right again. */
  data class ClockOffset(override val device: Int, val offset: Duration) : WorldStep

  data class Foreground(override val device: Int) : WorldStep

  data class Background(override val device: Int) : WorldStep

  data class BackUpNow(override val device: Int) : WorldStep

  /** The process dies between two steps, with no checkpoint involved. */
  data class ProcessDeath(override val device: Int) : WorldStep

  data class ArmKill(override val device: Int, val plan: KillPlan) : WorldStep

  data class FailNext(override val device: Int, val op: DriveOp, val fault: DriveFault) : WorldStep

  data class Chaos(override val device: Int, val rate: Double) : WorldStep

  data class Lag(override val device: Int, val create: Int, val delete: Int) : WorldStep

  data class DriveFull(override val device: Int, val full: Boolean) : WorldStep

  data class Thresholds(override val device: Int, val changeCount: Int) : WorldStep

  /**
   * Holds [device] the [nth] time it reaches [point] while it uploads, lets [other] add a
   * movimiento and upload it, then releases [device]. A change created while [device] is in the
   * middle of a compaction is watched: the compaction must neither name it nor delete it.
   */
  data class Interleave(
      override val device: Int,
      val point: SyncCheckpoint,
      val nth: Int,
      val other: Int,
      val minor: Long,
  ) : WorldStep

  /** The composite step that builds the conditions of one repair between [device] and [other]. */
  data class RepairProbe(
      override val device: Int,
      val other: Int,
      val repair: RepairKind,
      val variant: Boolean,
  ) : WorldStep

  /** A device that takes the account's existing dataset; [kill] fires inside the join. */
  data class Join(override val device: Int, val guestMovimientos: Int, val kill: KillPlan?) :
      WorldStep

  /**
   * The person erases the account's data on [device] after the fresh authentication. A [kill] ends
   * the process inside the erasure; the phone then resumes it by itself. The other devices are not
   * told: they find the marker at their next listing and erase their own data for the account.
   */
  data class EraseAccount(override val device: Int, val kill: ErasureKill?) : WorldStep

  /**
   * The person signs [device] in again with the same account after it erased or reacted: it joins
   * the dataset Drive offers, or starts a new one when Drive holds only markers.
   */
  data class FreshStart(override val device: Int) : WorldStep

  /** The connection of [device] stays down until a [GoOnline] or the next settling. */
  data class GoOffline(override val device: Int) : WorldStep

  data class GoOnline(override val device: Int) : WorldStep

  /** "Entendido" on the notice that [device]'s data was erased from another device. */
  data class AcknowledgeNotice(override val device: Int) : WorldStep
}

/** Where an erasure falls in a world, who is offline across it and who signs in afterwards. */
private class ErasePlan(
    val eraseAt: Int,
    private val random: Random,
) {
  private lateinit var erased: WorldStep.EraseAccount
  private lateinit var watcher: WorldStep.AcknowledgeNotice
  private val later = mutableMapOf<Int, MutableList<WorldStep>>()

  /** The steps the plan puts at [index]; the erase itself comes at [eraseAt]. */
  fun at(index: Int, joined: List<Int>): List<WorldStep> {
    if (index == eraseAt) return erase(joined)
    return later.remove(index).orEmpty()
  }

  private fun erase(joined: List<Int>): List<WorldStep> {
    val device = joined[random.nextInt(joined.size)]
    val kill =
        when (random.nextInt(ERASE_KILL_CHOICES)) {
          0 -> ErasureKill.AtStep(random.nextInt(1, LAST_ERASURE_STEP + 1))
          1 -> ErasureKill.beforeDelete(random.nextInt(1, MAX_KILLED_DELETE + 1))
          else -> null
        }
    erased = WorldStep.EraseAccount(device, kill)
    val others = joined - device
    val other = others[random.nextInt(others.size)]
    watcher = WorldStep.AcknowledgeNotice(other)
    val steps = mutableListOf<WorldStep>()
    if (random.nextInt(OFFLINE_ONE_IN) == 0) {
      steps += WorldStep.GoOffline(other)
      later.getOrPut(eraseAt + 1 + random.nextInt(ONLINE_SPREAD)) { mutableListOf() } +=
          WorldStep.GoOnline(other)
    }
    steps += erased
    if (random.nextInt(FRESH_ONE_IN_THREE) != 0) {
      later.getOrPut(eraseAt + 1 + random.nextInt(FRESH_SPREAD)) { mutableListOf() } +=
          WorldStep.FreshStart(device)
    }
    val ackAt = eraseAt + 2 + random.nextInt(FRESH_SPREAD)
    later.getOrPut(ackAt) { mutableListOf() } += watcher
    if (random.nextBoolean()) {
      later.getOrPut(ackAt + 1 + random.nextInt(FRESH_SPREAD)) { mutableListOf() } +=
          WorldStep.FreshStart(other)
    }
    return steps
  }

  companion object {
    private const val ERASE_KILL_CHOICES = 3
    private const val LAST_ERASURE_STEP = 9
    private const val MAX_KILLED_DELETE = 3
    private const val TAIL = 14
    private const val OFFLINE_ONE_IN = 3
    private const val ONLINE_SPREAD = 4
    private const val FRESH_ONE_IN_THREE = 3
    private const val FRESH_SPREAD = 5
    private const val SEEDS_PER_ERASE = 7L
    private val ERASE_SEEDS = setOf(2L, 4L)
    private const val ERASE_STREAM = 0xE7A5EL

    /**
     * Two seeds in seven carry an erasure. Its choices come from a stream of their own, so every
     * other step of a seed stays what it was without it.
     */
    fun of(seed: Long, count: Int, lastJoin: Int): ErasePlan? {
      if (Math.floorMod(seed, SEEDS_PER_ERASE) !in ERASE_SEEDS) return null
      val random = Random(seed xor ERASE_STREAM)
      val eraseAt = lastJoin + 1 + random.nextInt(maxOf(1, count - lastJoin - TAIL))
      return ErasePlan(eraseAt, random)
    }
  }
}

/**
 * A seeded multi-device world: two devices in two seeds out of three, otherwise three; device 0
 * associates first and the others join at generated moments; one seed in four has two devices race
 * through the association instead. A repair probe (`seed mod 5`) and one assertion of the
 * cuenta-currency lock are always among the steps, so a few seeds reach every repair. Every fourth
 * seed also carries a stale confirm probe, so a few seeds reach that situation too.
 */
internal class WorldScenario(val seed: Long, val setup: WorldSetup, val steps: List<WorldStep>) {
  override fun toString(): String = "WorldScenario(seed=$seed, $setup, ${steps.size} steps)"

  fun listing(): String = steps.withIndex().joinToString("\n") { (index, step) -> "#$index $step" }

  companion object {
    private const val MIN_STEPS = 30
    private const val STEP_SPREAD = 30
    private const val OPENING_ADDS = 3
    private const val JOIN_FROM = 2
    private const val DEVICES_IN_THREE = 3L
    private const val SEEDS_PER_RACE = 4L
    private const val SEEDS_PER_PROBE = 5L
    private const val SEEDS_PER_STALE_PROBE = 4L
    private const val STALE_PROBE_STREAM = 0x57A1EL
    private const val MAX_GUEST = 5
    private const val JOIN_KILL_ONE_IN = 3
    private const val RACE_KILL_ONE_IN = 2

    fun generate(seed: Long): WorldScenario {
      val random = Random(seed)
      val race = raceOf(seed, random)
      val setup =
          WorldSetup(
              deviceCount = if (Math.floorMod(seed, DEVICES_IN_THREE) == 2L) 3 else 2,
              association = if (random.nextInt(3) == 0) Association.Seeds else Association.Move,
              guestMovimientos = random.nextInt(0, MAX_GUEST),
              race = race,
              checksums = ChecksumMode.entries[random.nextInt(ChecksumMode.entries.size)],
              changeCount = random.nextInt(2, 6),
          )
      val count = MIN_STEPS + random.nextInt(STEP_SPREAD)
      val joinAt =
          setup.joiners.associateWith { random.nextInt(JOIN_FROM, maxOf(JOIN_FROM + 1, count / 2)) }
      val lastJoin = joinAt.values.maxOrNull() ?: 0
      val probeAt = lastJoin + 1 + random.nextInt(count - lastJoin - 1)
      val lockAt = lastJoin + 1 + random.nextInt(count - lastJoin - 1)
      val stale = staleProbeStream(seed)
      val staleAt = stale?.let { lastJoin + 1 + it.nextInt(count - lastJoin - 1) }
      val erasePlan = ErasePlan.of(seed, count, lastJoin)
      val joined = mutableListOf(0)
      if (race != null) joined += 1
      val steps = mutableListOf<WorldStep>()
      repeat(OPENING_ADDS) {
        steps +=
            WorldStep.Add(
                0,
                random.nextLong(1, 500_000),
                random.nextInt(1, 28),
                random.nextInt(),
                random.nextInt(),
            )
      }
      for (index in 0 until count) {
        joinAt
            .filterValues { it == index }
            .keys
            .forEach { device ->
              steps += join(device, random)
              joined += device
            }
        if (index == probeAt) steps += probe(seed, joined, random)
        if (stale != null && index == staleAt) steps += staleProbe(joined, stale)
        if (erasePlan != null) steps += erasePlan.at(index, joined)
        if (index == lockAt) {
          steps +=
              WorldStep.RefuseCuentaChange(
                  joined[random.nextInt(joined.size)],
                  random.nextInt(),
                  random.nextInt(),
              )
        }
        steps += randomStep(joined[random.nextInt(joined.size)], joined, random)
      }
      return WorldScenario(seed, setup, steps)
    }

    private fun raceOf(seed: Long, random: Random): AssociationRace? {
      if (Math.floorMod(seed, SEEDS_PER_RACE) != SEEDS_PER_RACE - 1) return null
      val lowerOn = Math.floorMod(seed / SEEDS_PER_RACE, 2L).toInt()
      val guest = random.nextInt(0, MAX_GUEST)
      val loser = 1 - lowerOn
      val kill =
          if (random.nextInt(RACE_KILL_ONE_IN) == 0) {
            val step =
                random.nextInt(AssociationSteps.CONVERGE.first, AssociationSteps.CONVERGE.last + 1)
            WorldKill(loser, KillPlan(SyncCheckpoint.AssociationStep(step), 1))
          } else {
            null
          }
      return AssociationRace(lowerOn, guest, kill)
    }

    private fun join(device: Int, random: Random): WorldStep.Join {
      val kill =
          if (random.nextInt(JOIN_KILL_ONE_IN) == 0) {
            val points =
                AssociationSteps.JOIN.map { SyncCheckpoint.AssociationStep(it) } +
                    listOf(SyncCheckpoint.AfterApplyFetch, SyncCheckpoint.AfterApply)
            KillPlan(points[random.nextInt(points.size)], 1)
          } else {
            null
          }
      return WorldStep.Join(device, random.nextInt(0, MAX_GUEST), kill)
    }

    private fun probe(seed: Long, joined: List<Int>, random: Random): WorldStep.RepairProbe {
      val first = joined[random.nextInt(joined.size)]
      val others = joined - first
      return WorldStep.RepairProbe(
          first,
          others[random.nextInt(others.size)],
          RepairKind.entries[Math.floorMod(seed, SEEDS_PER_PROBE).toInt()],
          random.nextBoolean(),
      )
    }

    /**
     * Its own stream, so a seed's other steps are the ones it would have without the probe; `null`
     * for the seeds that carry none.
     */
    private fun staleProbeStream(seed: Long): Random? =
        if (Math.floorMod(seed, SEEDS_PER_STALE_PROBE) == 1L) {
          Random(seed xor STALE_PROBE_STREAM)
        } else {
          null
        }

    private fun staleProbe(joined: List<Int>, random: Random): WorldStep.StaleConfirmProbe {
      val first = joined[random.nextInt(joined.size)]
      val others = joined - first
      return WorldStep.StaleConfirmProbe(
          first,
          others[random.nextInt(others.size)],
          random.nextLong(1, 500_000),
      )
    }

    private val killPoints =
        listOf(
            SyncCheckpoint.AfterStage,
            SyncCheckpoint.AfterCreate,
            SyncCheckpoint.AfterAcknowledge,
            SyncCheckpoint.AfterStagedDelete,
            SyncCheckpoint.AfterCleanupDelete,
            SyncCheckpoint.AfterApplyFetch,
            SyncCheckpoint.AfterApplyFetch,
            SyncCheckpoint.AfterApply,
            SyncCheckpoint.AfterApply,
        )

    private val interleavePoints =
        listOf(
            SyncCheckpoint.AfterStage,
            SyncCheckpoint.AfterCreate,
            SyncCheckpoint.AfterAcknowledge,
            SyncCheckpoint.AfterCleanupDelete,
            SyncCheckpoint.AfterApplyFetch,
            SyncCheckpoint.AfterApply,
        )

    private val waits = listOf(2.seconds, 10.seconds, 40.seconds, 3.minutes, 7.minutes, 25.minutes)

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

    /** Within the ten-minute tolerance, just beyond it, and far beyond the receive bound. */
    private val clockOffsets =
        listOf(
            Duration.ZERO,
            Duration.ZERO,
            Duration.ZERO,
            90.seconds,
            (-3).minutes,
            9.minutes,
            (-9).minutes,
            12.minutes,
            25.minutes,
            (-2).hours,
        )

    @Suppress("CyclomaticComplexMethod", "LongMethod", "MagicNumber")
    private fun randomStep(device: Int, joined: List<Int>, random: Random): WorldStep =
        when (random.nextInt(100)) {
          in 0..11 ->
              WorldStep.Add(
                  device,
                  random.nextLong(1, 500_000),
                  random.nextInt(1, 28),
                  random.nextInt(),
                  random.nextInt(),
              )
          in 12..19 ->
              WorldStep.Edit(
                  device,
                  random.nextInt(),
                  random.nextLong(1, 500_000),
                  random.nextInt(),
              )
          in 20..24 -> WorldStep.Delete(device, random.nextInt())
          in 25..27 -> WorldStep.Undo(device)
          in 28..30 -> WorldStep.AddTag(device, random.nextInt(1000))
          in 31..32 -> WorldStep.RenameTag(device, random.nextInt(), random.nextInt(1000))
          in 33..34 -> WorldStep.DeleteTag(device, random.nextInt())
          in 35..36 -> WorldStep.AddCuenta(device, random.nextInt())
          in 37..38 -> WorldStep.ArchiveCuenta(device, random.nextInt(), random.nextBoolean())
          in 39..40 -> WorldStep.DeleteCuenta(device, random.nextInt())
          in 41..42 ->
              WorldStep.AddPresupuesto(
                  device,
                  random.nextInt(),
                  random.nextInt(),
                  random.nextLong(1_000, 900_000),
              )
          in 43..44 ->
              WorldStep.EditPresupuesto(device, random.nextInt(), random.nextLong(1_000, 900_000))
          in 45..46 -> WorldStep.DeletePresupuesto(device, random.nextInt())
          in 47..48 -> WorldStep.SetMonedaPrincipal(device, random.nextInt())
          in 49..50 ->
              WorldStep.AddRecurrencia(device, random.nextLong(1, 500_000), random.nextInt())
          in 51..53 ->
              WorldStep.ConfirmOccurrence(device, random.nextInt(), random.nextLong(1, 500_000))
          in 54..65 -> WorldStep.Wait(device, waits[random.nextInt(waits.size)])
          in 66..68 -> WorldStep.Offline(device, waits[random.nextInt(waits.size)])
          in 69..71 ->
              WorldStep.ClockOffset(device, clockOffsets[random.nextInt(clockOffsets.size)])
          in 72..73 -> WorldStep.Foreground(device)
          in 74..75 -> WorldStep.Background(device)
          in 76..79 -> WorldStep.BackUpNow(device)
          in 80..81 -> WorldStep.ProcessDeath(device)
          in 82..87 ->
              WorldStep.ArmKill(
                  device,
                  KillPlan(killPoints[random.nextInt(killPoints.size)], random.nextInt(1, 4)),
              )
          in 88..90 -> {
            val op = DriveOp.entries[random.nextInt(DriveOp.entries.size)]
            WorldStep.FailNext(device, op, faultFor(op, random))
          }
          in 91..92 -> WorldStep.Chaos(device, if (random.nextBoolean()) 0.0 else 0.12)
          in 93..94 -> WorldStep.Lag(device, random.nextInt(0, 4), random.nextInt(0, 4))
          95 -> WorldStep.DriveFull(device, random.nextBoolean())
          96 -> WorldStep.Thresholds(device, random.nextInt(2, 6))
          else -> {
            val others = joined - device
            if (others.isEmpty()) return WorldStep.BackUpNow(device)
            WorldStep.Interleave(
                device,
                interleavePoints[random.nextInt(interleavePoints.size)],
                random.nextInt(1, 3),
                others[random.nextInt(others.size)],
                random.nextLong(1, 500_000),
            )
          }
        }
  }
}
