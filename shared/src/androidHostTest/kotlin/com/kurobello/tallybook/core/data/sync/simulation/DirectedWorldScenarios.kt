package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/*
 * The directed scenarios of the multi-device simulation: fixed virtual times, fixed dataset IDs, no
 * randomness. "The nth hit" is 1-based and counts the times that device reaches the checkpoint (or
 * makes a Drive call of that operation) after the gate (or hook) is armed, in whatever process
 * incarnation. A scenario arms immediately before the cycle under test, so nth = 1 is the first hit
 * inside that cycle: with nothing to publish it is the compaction base's, and with an edit waiting
 * it is the publish that comes first (the compaction's own is then the 2nd).
 */

internal val QUIET_THRESHOLDS = CompactionThresholds(changeCount = 99, minBytes = 1_000_000)
internal val EAGER_THRESHOLDS = CompactionThresholds(changeCount = 3, minBytes = 1L shl 20)

/**
 * A world under a scenario's control: every local edit goes through here so the [WriteLog] knows
 * it, and [check] runs the invariants of the world once the scenario is over.
 */
internal class Scene(val world: SimWorld) {
  val writes = WriteLog()
  val invariants = WorldInvariants(world, writes)

  val drive: FakeDrive
    get() = world.drive

  suspend fun add(device: SimDevice, minor: Long, day: Int = 1): String =
      device.insertMovimiento(minor, day).also { writes.record(device) }

  suspend fun edit(device: SimDevice, id: String, minor: Long, day: Int = 1) {
    device.editMovimiento(id, minor, day)
    writes.record(device)
  }

  suspend fun remove(device: SimDevice, id: String) {
    device.deleteMovimiento(id)
    writes.record(device)
  }

  /** Records what the devices wrote and lets time pass for everyone. */
  suspend fun advance(duration: Duration) {
    writes.recordAll(world)
    world.advance(duration)
    writes.recordAll(world)
  }

  /** An edit on [device] followed by a cycle that uploads it; returns the file it created. */
  suspend fun upload(device: SimDevice, minor: Long, day: Int = 1): Upload {
    val before = drive.audit.size
    val id = add(device, minor, day)
    world.run(device) {
      backUpNow()
      settle()
    }
    writes.record(device)
    val file =
        drive.audit
            .drop(before)
            .filterIsInstance<DriveEvent.Created>()
            .first { it.device == device.index && it.properties.kind == SyncFileKind.Change }
            .id
    return Upload(id, file)
  }

  /** An edit and a cycle on [device], whatever the cycle comes to (a kill may cut it short). */
  suspend fun editAndSync(device: SimDevice, minor: Long, day: Int = 1): String {
    val id = add(device, minor, day)
    world.run(device) {
      backUpNow()
      settle()
    }
    writes.record(device)
    return id
  }

  suspend fun check() = invariants.check()

  /** [devices] erased the account or reacted to an erase: what they wrote is no longer promised. */
  fun left(vararg devices: SimDevice) = devices.forEach { writes.forget(it.index) }

  /** A fresh start created a new dataset: nothing of the old epoch is promised any more. */
  fun newEpoch() = writes.newEpoch()

  /**
   * One more compaction on every device, as [WorldInvariants.check] does it, for a world whose
   * poison files were removed with the debug tool before it could run.
   */
  suspend fun compactEachDevice() {
    world.settleToIdle("the settling before the final compactions")
    writes.recordAll(world)
    for (device in world.devices) {
      val before = device.tuning.thresholds
      device.tuning.thresholds = CompactionThresholds(1, 1L shl 20)
      add(device, 777, 28)
      world.settleToIdle("the compaction of device ${device.index}")
      writes.recordAll(world)
      device.tuning.thresholds = before
    }
  }

  /**
   * The invariants hold except that the debug tool's removal of [removed] poison files is, by
   * design, a delete no manifest covers: those, and only those, are the unproven deletes.
   */
  fun assertOnlyPoisonRemovalsUnproven(removed: Set<String>) {
    val unexpected =
        invariants.violations().filterNot { violation ->
          violation.invariant == Invariant.DeleteProvenance &&
              removed.any { violation.detail.contains(it) }
        }
    assertEquals(
        emptyList(),
        unexpected.map { it.toString() },
        "violations beyond the poison removals",
    )
    val flagged = invariants.violations().filter { it.invariant == Invariant.DeleteProvenance }
    assertEquals(removed.size, flagged.size, "every removal is a poison file deleted by the tool")
  }

  suspend fun assertConverged() {
    val hashes = world.localHashes()
    assertEquals(1, hashes.toSet().size, "every device hashes alike: $hashes")
  }
}

/** The movimiento an edit created and the Drive file that carried it. */
internal class Upload(val movimiento: String, val file: String)

/** Device 0 creates the dataset, device 1 joins, both settle and compact only when told to. */
internal suspend fun SimWorld.joinedPair() {
  associateFirst(Association.Seeds)
  join(1)
  settleToIdle("the join")
  devices.forEach { it.tuning.thresholds = QUIET_THRESHOLDS }
}

/** The Drive events from [fromSeq] on. */
internal fun FakeDrive.eventsFrom(fromSeq: Int): List<DriveEvent> = audit.drop(fromSeq)

internal fun FakeDrive.createdFrom(fromSeq: Int): List<DriveEvent.Created> =
    eventsFrom(fromSeq).filterIsInstance<DriveEvent.Created>()

internal fun FakeDrive.deletedFrom(fromSeq: Int): List<DriveEvent.Deleted> =
    eventsFrom(fromSeq).filterIsInstance<DriveEvent.Deleted>()

/** The first base [device] created from [fromSeq] on: the compaction a scenario watches. */
internal fun FakeDrive.baseOf(
    device: Int,
    fromSeq: Int,
    excluding: Set<String> = emptySet(),
): DriveEvent.Created =
    assertNotNull(
        createdFrom(fromSeq).firstOrNull {
          it.device == device && it.properties.kind == SyncFileKind.Base && it.id !in excluding
        },
        "device $device created no base after #$fromSeq",
    )

internal fun FakeDrive.manifestOf(base: DriveEvent.Created): Set<String> =
    DriveReader(this).envelope(base).base?.manifest.orEmpty().toSet()

/** The bases Drive holds that no other listed base supersedes. */
internal fun FakeDrive.currentBases(): Set<String> {
  val bases = propertiesById.filterValues { it.kind == SyncFileKind.Base }
  return bases.keys - bases.values.flatMap { it.supersedes }.toSet()
}

/** Where in a compaction another device writes its change. */
internal sealed interface CompactionWindow {
  /** The compacting device is held the [nth] time it reaches [point] after arming. */
  data class Held(
      val point: SyncCheckpoint,
      val nth: Int,
      val publishesFirst: Boolean = false,
  ) : CompactionWindow

  /** A Drive call hook fires before the [nth] call of [op] by the compacting device. */
  data class OnCall(val op: DriveOp, val nth: Int) : CompactionWindow
}

/** What a foreign-change scenario found, for the assertions that differ per window. */
internal class ForeignChangeRun(
    val compactor: SimDevice,
    val other: SimDevice,
    val foreign: Upload,
    val fromSeq: Int,
    val base: DriveEvent.Created?,
    val deletedByOther: Set<String>,
)

/**
 * Device 0 compacts while device 1 uploads the change `F` inside [window]. Device 0 holds three own
 * uploads (applied, uncovered) when its thresholds drop at the start of the cycle under test, so
 * the cycle has nothing to apply and its compaction base is the first (or, after an extra edit, the
 * second) acknowledgement. Returns once device 0's cycle has ended; the caller asserts.
 */
internal suspend fun Scene.compactWhileOtherUploads(
    window: CompactionWindow,
    alreadyDeletedByOther: Boolean = false,
): ForeignChangeRun {
  val (compactor, other) = world.devices
  repeat(3) {
    add(compactor, 1_000L + it, it + 1)
    world.run(compactor) { backUpNow() }
    advance(1.minutes)
  }
  world.run(other) { backUpNow() }
  compactor.tuning.thresholds = EAGER_THRESHOLDS
  if ((window as? CompactionWindow.Held)?.publishesFirst == true) add(compactor, 4_000L, 4)

  val fromSeq = drive.audit.size
  var foreign: Upload? = null
  var deletedByOther: Set<String> = emptySet()
  suspend fun otherWrites() {
    if (alreadyDeletedByOther) {
      other.tuning.thresholds = EAGER_THRESHOLDS
      repeat(3) { upload(other, 2_000L + it, 10 + it) }
      other.tuning.thresholds = QUIET_THRESHOLDS
      deletedByOther =
          drive.deletedFrom(fromSeq).filter { it.device == other.index }.map { it.id }.toSet()
    }
    foreign = upload(other, 7_000L, 20)
  }
  when (window) {
    is CompactionWindow.Held -> {
      val gate = compactor.suspendAt(window.point, window.nth)
      val job = world.launch(compactor) { backUpNow() }
      compactor.advanceUntilHeld(gate)
      assertHeldAt(window, compactor.index, fromSeq)
      otherWrites()
      gate.release()
      compactor.advance(10.seconds)
      assertTrue(job.isCompleted, "the held cycle finished after the release")
    }
    is CompactionWindow.OnCall -> {
      drive.onCall(compactor.index, window.op, window.nth) { otherWrites() }
      world.run(compactor) { backUpNow() }
    }
  }
  val change = assertNotNull(foreign, "the window never opened")
  val base =
      drive.createdFrom(fromSeq).firstOrNull {
        it.device == compactor.index && it.properties.kind == SyncFileKind.Base
      }
  return ForeignChangeRun(compactor, other, change, fromSeq, base, deletedByOther)
}

/** The compactor is held where [window] says: what Drive holds proves how far its cycle got. */
private fun Scene.assertHeldAt(window: CompactionWindow.Held, compactor: Int, fromSeq: Int) {
  val created = drive.createdFrom(fromSeq).filter { it.device == compactor }
  val bases = created.filter { it.properties.kind == SyncFileKind.Base }
  val deletes = drive.deletedFrom(fromSeq).count { it.device == compactor }
  val (expectedBases, expectedDeletes) =
      when {
        window.publishesFirst -> 0 to 0
        window.point == SyncCheckpoint.AfterStage -> 0 to 0
        window.point == SyncCheckpoint.AfterCleanupDelete -> 1 to 1
        else -> 1 to 0
      }
  assertEquals(expectedBases, bases.size, "bases created by the held device at ${window.point}")
  assertEquals(expectedDeletes, deletes, "deletes made by the held device at ${window.point}")
  if (window.publishesFirst) {
    assertEquals(1, created.size, "only the publish before the compaction exists")
  }
  if (window.point == SyncCheckpoint.AfterStage && !window.publishesFirst) {
    assertEquals(emptyList(), created, "the base is staged, not created")
  }
}

/**
 * The compactor deleted exactly what its own base's manifest names, minus the bases that base
 * supersedes (the protection) and minus what the other device had already removed.
 */
internal fun FakeDrive.assertDeletedExactlyThePlan(run: ForeignChangeRun) {
  val base = assertNotNull(run.base, "the compactor created no base")
  val plan = manifestOf(base) - base.properties.supersedes.toSet() - base.id
  val deleted =
      deletedFrom(run.fromSeq).filter { it.device == run.compactor.index }.map { it.id }.toSet()
  assertEquals(
      plan - run.deletedByOther,
      deleted,
      "the compactor deleted exactly its plan's set, less what the other device had removed",
  )
  assertFalse(run.foreign.file in deleted, "the foreign change was not deleted")
}
