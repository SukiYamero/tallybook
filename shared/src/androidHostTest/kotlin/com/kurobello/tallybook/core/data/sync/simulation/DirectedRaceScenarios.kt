package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Deferred

/** The association step that retains the new dataset, just before it opens. */
internal val RETAINED_STEP = SyncCheckpoint.AssociationStep(5)

internal fun datasetId(value: String): DatasetId = checkNotNull(DatasetId.parse(value))

/**
 * The two-copies race on every device of the world: each links the account, inspects the empty
 * Drive, then creates its own dataset from the guest rows it holds, none having uploaded anything.
 * [heldAtRetain] is held at association step 5 until every other device has finished creating, and
 * released after. Nothing is in the foreground afterwards: the caller brings devices to it.
 */
internal suspend fun SimWorld.raceToCreate(heldAtRetain: Int? = null, guestEach: Int = 1) {
  devices.forEach { device ->
    device.boot()
    repeat(guestEach) { device.insertMovimiento(1_000L * (device.index + 1) + it, it + 1) }
    device.linkAccount()
  }
  devices.forEach { device ->
    val inspection = device.inspect()
    check(inspection is AssociationInspection.Offer) { "Device ${device.index} saw $inspection" }
  }
  val held = heldAtRetain?.let { devices[it] }
  val gate = held?.suspendAt(RETAINED_STEP, 1)
  val runs = mutableListOf<Pair<SimDevice, Deferred<Unit?>>>()
  if (held != null) {
    runs += held to held.association().move()
    held.advanceUntilHeld(checkNotNull(gate))
  }
  devices.filter { it !== held }.forEach { runs += it to it.association().move() }
  suspend fun finish(device: SimDevice, run: Deferred<Unit?>) {
    check(run.await() != null) { "The creation on device ${device.index} failed" }
    device.settleUntil("the dataset of device ${device.index} opens") { device.isGoogleOpen }
  }
  runs.filter { it.first !== held }.forEach { (device, run) -> finish(device, run) }
  gate?.release()
  runs.filter { it.first === held }.forEach { (device, run) -> finish(device, run) }
  devices.forEach { it.log.add("created ${it.session.dataset.id}") }
}

/**
 * Every device publishes its own dataset first, the highest ID first, so that each one's files are
 * on Drive before the lower dataset's are seen; then the foreground makes the losers converge.
 */
internal suspend fun Scene.convergeAll() {
  world.devices
      .sortedByDescending { it.session.dataset.id.value }
      .forEach { device ->
        world.run(device) { backUpNow() }
        advance(CONVERGE_WAIT)
      }
  world.foregroundAll()
  advance(CONVERGE_WAIT)
  world.foregroundAll()
  advance(CONVERGE_WAIT)
  world.settleToIdle("the convergence")
  writes.recordAll(world)
}

private val CONVERGE_WAIT = 2.minutes

/**
 * Every file of [former] was deleted by a device whose own verified base, created before the delete
 * in [winner] (or, unless [onlyWinnerBases], in [former] itself, by its own compaction before the
 * convergence), names it, and none is left on Drive.
 */
internal fun FakeDrive.assertFormerFilesDeletedByTheWinner(
    former: DatasetId,
    winner: DatasetId,
    onlyWinnerBases: Boolean = false,
) {
  val created = audit.filterIsInstance<DriveEvent.Created>()
  val formerFiles = created.filter { it.properties.datasetId == former }
  assertTrue(formerFiles.isNotEmpty(), "the former dataset had files")
  assertEquals(
      emptyList(),
      formerFiles.filter { hasFile(it.id) }.map { it.id },
      "no file of the former dataset is left",
  )
  val deletes = audit.filterIsInstance<DriveEvent.Deleted>()
  formerFiles.forEach { file ->
    val delete = deletes.filter { it.id == file.id }
    assertTrue(delete.isNotEmpty(), "${file.id} was deleted")
    delete.forEach {
      val evidence = checkNotNull(it.evidence)
      val base = created.first { base -> base.id == evidence.verifiedBase }
      val allowed = if (onlyWinnerBases) setOf(winner) else setOf(winner, former)
      assertTrue(base.properties.datasetId in allowed, "${file.id} went by a base of $allowed")
      assertEquals(it.device, base.device, "by the deleting device's own base")
      assertTrue(base.seq < it.seq, "created before the delete")
      assertTrue(file.id in manifestOf(base), "and the base's stored manifest names it")
    }
  }
}
