package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.AssociationSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Deferred

private const val LOWEST = "a0a0a0a0-0000"
private const val HIGHER = "b0b0b0b0-0000"

private val SYNC_POINTS =
    listOf(
        SyncCheckpoint.AfterStage,
        SyncCheckpoint.AfterCreate,
        SyncCheckpoint.AfterAcknowledge,
        SyncCheckpoint.AfterStagedDelete,
        SyncCheckpoint.AfterCleanupDelete,
        SyncCheckpoint.AfterApplyFetch,
        SyncCheckpoint.AfterApply,
    )

/**
 * Scenario 12: the kill matrix. One fixed flow per group of checkpoints is killed once on each
 * device that reaches the checkpoint, at its first hit counted from arming at the start of the
 * flow, and every run must fire the kill, restart, converge, delete nothing unproven and lose no
 * write. A kill is a snapshot of the data directory at the instant, so what the dying process still
 * writes does not count.
 */
class DirectedKillMatrixTest {
  @Test
  fun `a kill at every sync checkpoint on either device converges`() {
    for (device in 0..1) {
      for (point in SYNC_POINTS) {
        matrixRun("kill d$device at $point") { syncFlow(device, point) }
      }
    }
  }

  @Test
  fun `a kill at every creation step on either device converges`() {
    for (device in 0..1) {
      for (step in AssociationSteps.MOVE) {
        matrixRun("kill d$device at creation step $step") { creationFlow(device, step) }
      }
    }
  }

  @Test
  fun `a kill at every join step converges`() {
    for (step in AssociationSteps.JOIN) {
      matrixRun("kill d1 at join step $step") { joinFlow(step) }
    }
  }

  @Test
  fun `a kill at every convergence step of the losing device converges`() {
    for (loserIs in 0..1) {
      for (step in AssociationSteps.CONVERGE) {
        matrixRun("kill loser d$loserIs at convergence step $step") {
          convergenceFlow(loserIs, step)
        }
      }
    }
  }

  private fun matrixRun(label: String, flow: suspend SimWorld.() -> Unit) {
    val ids =
        when {
          label.contains("loser d0") -> listOf(listOf(HIGHER), listOf(LOWEST))
          label.contains("loser d1") -> listOf(listOf(LOWEST), listOf(HIGHER))
          else -> emptyList()
        }
    try {
      runWorld(2, datasetIds = ids) { flow() }
    } catch (error: AssertionError) {
      throw AssertionError("$label: ${error.message}", error)
    } catch (error: IllegalStateException) {
      throw AssertionError("$label: ${error.message}", error)
    }
  }

  /**
   * Join, concurrent edits, a compaction on each device, an upload on the other, all killed once.
   */
  private suspend fun SimWorld.syncFlow(killed: Int, point: SyncCheckpoint) {
    val scene = Scene(this)
    associateFirst(Association.Move, guestMovimientos = 1)
    join(1, guestMovimientos = 1)
    settleToIdle("the join")
    scene.writes.recordAll(this)
    val (a, b) = devices
    devices.forEach { it.tuning.thresholds = EAGER_THRESHOLDS }
    if (point == SyncCheckpoint.AfterStagedDelete) {
      drive.failNext(killed, DriveOp.Create, DriveFault.CorruptUpload)
    }
    devices[killed].arm(KillPlan(point, 1))

    scene.editAndSync(b, 1_000, 1)
    repeat(3) { scene.editAndSync(a, 2_000L + it, 2 + it) }
    repeat(3) { scene.editAndSync(b, 3_000L + it, 5 + it) }
    scene.advance(2.minutes)

    assertEquals(listOf(point), devices[killed].kills, "the kill fired at $point")
    assertEquals(2, devices[killed].boots, "and the device restarted once")
    scene.check()
    scene.assertConverged()
    checkNoFailures()
  }

  /** The device creates its dataset while a kill is armed at [step]; the other creates unarmed. */
  private suspend fun SimWorld.creationFlow(killed: Int, step: Int) {
    val scene = Scene(this)
    val victim = devices[killed]
    devices.forEach { device ->
      device.boot()
      device.insertMovimiento(1_000L * (device.index + 1), device.index + 1)
      device.linkAccount()
    }
    devices.forEach { assertIs<AssociationInspection.Offer>(it.inspect()) }
    victim.arm(KillPlan(SyncCheckpoint.AssociationStep(step), 1))
    val runs = devices.map { it to it.association().move() }
    var waited = 0
    while (victim.kills.isEmpty() && waited++ < MAX_WAIT_SECONDS) victim.advance(1.seconds)
    assertEquals(1, victim.kills.size, "the kill fired at creation step $step")
    for ((device, run) in runs.filter { it.first !== victim }) {
      assertTrue(run.await() != null, "device ${device.index} created its dataset")
    }
    victim.retryUntilOpen { association().move() }
    devices.forEach { it.settleUntil("a dataset opens") { it.isGoogleOpen } }
    scene.convergeAll()
    scene.check()
    scene.assertConverged()
    checkNoFailures()
  }

  /** Device 1 joins the account's dataset with a kill armed at [step] of the join. */
  private suspend fun SimWorld.joinFlow(step: Int) {
    val scene = Scene(this)
    associateFirst(Association.Move, guestMovimientos = 1)
    val joiner = devices[1]
    joiner.boot()
    joiner.insertMovimiento(5_000, 5)
    joiner.linkAccount()
    val offer = joiner.inspect()
    assertIs<AssociationInspection.Join>(offer)
    joiner.arm(KillPlan(SyncCheckpoint.AssociationStep(step), 1))
    joiner.association().join(offer.datasetId)
    var waited = 0
    while (joiner.kills.isEmpty() && waited++ < MAX_WAIT_SECONDS) joiner.advance(1.seconds)
    assertEquals(1, joiner.kills.size, "the kill fired at join step $step")
    joiner.retryUntilOpen {
      val again = inspect()
      assertIs<AssociationInspection.Join>(again)
      association().join(again.datasetId)
    }
    joiner.settleUntil("the joined dataset opens") { joiner.isGoogleOpen }
    joiner.foreground()
    scene.advance(2.minutes)
    scene.writes.recordAll(this)
    scene.check()
    scene.assertConverged()
    checkNoFailures()
  }

  /** Two datasets race; the loser's convergence is killed at [step], then everything converges. */
  private suspend fun SimWorld.convergenceFlow(loser: Int, step: Int) {
    val scene = Scene(this)
    raceToCreate(heldAtRetain = 0)
    val victim = devices[loser]
    devices
        .sortedByDescending { it.session.dataset.id.value }
        .forEach {
          run(it) { backUpNow() }
          scene.advance(1.minutes)
        }
    victim.arm(KillPlan(SyncCheckpoint.AssociationStep(step), 1))
    scene.convergeAll()
    assertEquals(1, victim.kills.size, "the kill fired at convergence step $step")
    scene.convergeAll()
    assertEquals(setOf(datasetId(LOWEST)), datasetIdsOpen().values.toSet())
    scene.check()
    scene.assertConverged()
    checkNoFailures()
  }

  /**
   * After the restart the person finds the app in whatever state recovery left: a Google dataset
   * (done) or the guest dataset (the attempt was undone), in which case they try again.
   */
  private suspend fun SimDevice.retryUntilOpen(attempt: suspend SimDevice.() -> Any?) {
    settle()
    if (!isGoogleOpen) {
      log.add("recovery left the guest dataset: trying again")
      val run = attempt()
      if (run is Deferred<*>) {
        var waited = 0
        while (!run.isCompleted && waited++ < MAX_WAIT_SECONDS) advance(1.seconds)
      }
    }
  }

  private companion object {
    const val MAX_WAIT_SECONDS = 60
  }
}
