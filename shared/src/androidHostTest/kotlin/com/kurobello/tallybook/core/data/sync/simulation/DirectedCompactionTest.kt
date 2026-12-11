package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val GRANT = DriveAccessGrant("directed-token", GoogleScopes.driveAccess)

/**
 * Scenario 2 (two devices compact at once) and the cleanup edge cases of the multi-writer rules.
 */
class DirectedCompactionTest {
  @Test
  fun `a verified base that another device's cleanup removed ends the cycle up to date without an error`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        repeat(3) {
          scene.add(a, 1_000L + it, it + 1)
          run(a) { backUpNow() }
          scene.advance(1.minutes)
        }
        run(b) { backUpNow() }
        a.tuning.thresholds = EAGER_THRESHOLDS
        val fromSeq = drive.audit.size
        val gate = a.suspendAt(SyncCheckpoint.AfterAcknowledge, 1)
        val held = launch(a) { backUpNow() }
        a.advanceUntilHeld(gate)
        val verified = drive.baseOf(a.index, fromSeq).id

        b.tuning.thresholds = EAGER_THRESHOLDS
        repeat(6) { scene.editAndSync(b, 3_000L + it, 10 + it) }
        assertTrue(
            drive.deletedFrom(fromSeq).any { it.id == verified && it.device == b.index },
            "the other device's second compaction deleted the first one's verified base",
        )
        assertTrue(a.stateStore().cleanupIds().isNotEmpty(), "the held cleanup is still owed")

        gate.release()
        a.advance(10.seconds)
        assertTrue(held.isCompleted)
        assertEquals(emptySet(), a.stateStore().cleanupIds(), "the cleanup set was dropped")
        assertEquals(
            emptyList(),
            drive.deletedFrom(fromSeq).filter { it.device == a.index },
            "and nothing was deleted by it",
        )
        assertContains(a.telemetry.crumbs, SyncBreadcrumb.CleanupSuperseded)
        assertTrue(a.telemetry.events.none { it.key == SyncEventKey.COMPACTION_ABORTED })
        assertIs<SyncStatus.UpToDate>(a.inSession<SyncCoordinator>().status.value)
        assertEquals(null, a.pauseNow())
        scene.check()
        checkNoFailures()
      }

  @Test
  fun `two devices that compact at once leave two bases, a third cycle folds both, in either release order`() {
    for (order in listOf(listOf(0, 1), listOf(1, 0))) {
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        repeat(3) {
          scene.editAndSync(a, 1_000L + it, it + 1)
          scene.advance(1.minutes)
        }
        run(b) { backUpNow() }
        devices.forEach { it.tuning.thresholds = EAGER_THRESHOLDS }
        val fromSeq = drive.audit.size
        val gates = devices.map { it.suspendAt(SyncCheckpoint.AfterStage, 1) }
        devices.forEach { device -> launch(device) { backUpNow() } }
        devices.forEach { it.advanceUntilHeld(gates[it.index]) }

        order.forEach { index ->
          gates[index].release()
          advance(1.minutes)
        }
        settle()

        val bases = drive.createdFrom(fromSeq).filter { it.properties.kind.name == "Base" }
        assertEquals(setOf(0, 1), bases.map { it.device }.toSet(), "each device made its base")
        assertEquals(2, drive.currentBases().size, "two current bases stand at once")
        val deletes = drive.deletedFrom(fromSeq)
        assertEquals(
            setOf(order.first()),
            deletes.map { it.device }.toSet(),
            "the device released first deleted what both manifests name; the other got 404s",
        )
        val calls = devices.flatMap { d -> d.view.calls.filter { it.startsWith("delete:") } }
        assertTrue(
            calls.groupingBy { it }.eachCount().any { it.value > 1 },
            "a file both manifests name was deleted by one and answered 404 to the other",
        )

        a.tuning.thresholds = EAGER_THRESHOLDS
        repeat(3) { scene.editAndSync(a, 5_000L + it, 12 + it) }
        scene.advance(2.minutes)
        assertEquals(1, drive.currentBases().size, "the third cycle folded both bases")
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }
    }
  }

  @Test
  fun `the checker catches a delete outside the compactor's plan`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val run = scene.compactWhileOtherUploads(CompactionWindow.OnCall(DriveOp.Download, 1))
        scene.invariants.watchForeignChange(run.foreign.file, run.compactor.index, run.fromSeq)
        settleToIdle("the foreign change is applied")
        assertTrue(
            Invariant.DeleteProvenance !in scene.invariants.violations().map { it.invariant },
            "every delete so far is proven",
        )

        run.compactor.view.delete(GRANT, run.foreign.file)

        val kinds = scene.invariants.violations().map { it.invariant }.toSet()
        assertContains(kinds, Invariant.DeleteProvenance)
        assertContains(kinds, Invariant.ForeignChangeSurvives)
        val failure = assertFailsWith<AssertionError> { scene.invariants.assertHolds() }
        assertContains(failure.message.orEmpty(), run.foreign.file)
      }
}
