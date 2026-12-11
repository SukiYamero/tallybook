package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.AssociationSteps
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException

private val QUIET = CompactionThresholds(changeCount = 99, minBytes = 1_000_000)
private val EAGER = CompactionThresholds(changeCount = 3, minBytes = 1)
private val GRANT = DriveAccessGrant("token", GoogleScopes.driveAccess)

private data class ForeignRun(val foreign: String, val auditAtArming: Int)

class SimGateTest {
  @Test
  fun `a device held after its acknowledgement lets another upload and then completes`() =
      runWorld(2) {
        joinedPair()
        val (first, second) = devices
        val gate = first.suspendAt(SyncCheckpoint.AfterAcknowledge, 1)

        val held = first.insertMovimiento(1_000)
        first.advanceUntilHeld(gate)
        val meanwhile =
            run(second) {
              val id = insertMovimiento(2_000)
              backUpNow()
              settle()
              id
            }

        assertTrue(gate.isHeld, "the first device is still held")
        assertEquals(1_000L, second.liveMovimientos()[held], "the held upload is already in Drive")
        assertNull(first.liveMovimientos()[meanwhile], "the first has not seen the other's")
        gate.release()
        settleToIdle("the release")

        assertFalse(gate.isHeld)
        devices.forEach {
          assertEquals(
              mapOf(held to 1_000L, meanwhile to 2_000L),
              it.liveMovimientos(),
              "device ${it.index}",
          )
        }
        assertConverged()
      }

  @Test
  fun `nth counts the hits from the moment the gate is armed`() =
      runWorld(2) {
        joinedPair()
        val first = this[0]
        first.insertMovimiento(1_000)
        first.backUpNow()
        first.advance(1.minutes)

        val next = first.suspendAt(SyncCheckpoint.AfterAcknowledge, 1)
        val afterNext = first.suspendAt(SyncCheckpoint.AfterAcknowledge, 2)
        first.insertMovimiento(2_000)
        first.advanceUntilHeld(next)

        assertEquals(1, next.hits, "the hit before arming is not counted")
        assertFalse(afterNext.isHeld)
        next.release()
        first.advance(1.minutes)
        assertFalse(afterNext.isHeld, "one hit since arming is not the second")

        first.insertMovimiento(3_000)
        first.advanceUntilHeld(afterNext)
        assertEquals(2, afterNext.hits)
        afterNext.release()
        settleToIdle("the second gate")
        assertConverged()
      }

  @Test
  fun `two held devices resume in either order and converge`() {
    listOf(listOf(0, 1), listOf(1, 0)).forEach { order ->
      runWorld(2) {
        joinedPair()
        val gates = devices.map { it.suspendAt(SyncCheckpoint.AfterAcknowledge, 1) }
        val ids = devices.map { device ->
          device.insertMovimiento(1_000L * (device.index + 1)).also {
            launch(device) { backUpNow() }
          }
        }
        devices.forEach { it.advanceUntilHeld(gates[it.index]) }
        assertTrue(gates.all { it.isHeld }, "both devices are held at once")

        order.forEach { index ->
          gates[index].release()
          advance(1.minutes)
        }
        settleToIdle("the release in order $order")

        devices.forEach { device ->
          assertEquals(
              mapOf(ids[0] to 1_000L, ids[1] to 2_000L),
              device.liveMovimientos(),
              "order $order, device ${device.index}",
          )
        }
        assertConverged()
      }
    }
  }

  @Test
  fun `a gate works at every checkpoint of a cycle that applies, publishes and compacts`() {
    val points =
        listOf(
            SyncCheckpoint.AfterApplyFetch,
            SyncCheckpoint.AfterApply,
            SyncCheckpoint.AfterStage,
            SyncCheckpoint.AfterCreate,
            SyncCheckpoint.AfterAcknowledge,
            SyncCheckpoint.AfterCleanupDelete,
        )
    points.forEach { point ->
      runWorld(2) {
        joinedPair()
        val (first, second) = devices
        first.tuning.thresholds = EAGER
        repeat(2) {
          first.insertMovimiento(1_000L + it)
          first.backUpNow()
          first.advance(1.minutes)
        }
        val foreign = run(second) { insertMovimiento(5_000).also { backUpNow() } }
        val gate = first.suspendAt(point, 1)
        val own = first.insertMovimiento(6_000)
        first.advanceUntilHeld(gate)

        val late = run(second) { insertMovimiento(7_000).also { backUpNow() } }
        gate.release()
        settleToIdle("a gate at $point")

        devices.forEach {
          assertEquals(
              setOf(foreign, own, late),
              it.liveMovimientos().keys.intersect(setOf(foreign, own, late)),
              "$point, device ${it.index}",
          )
        }
        assertConverged()
        checkNoFailures()
      }
    }
  }

  @Test
  fun `a gate holds a device at the staged delete that follows a corrupt upload`() =
      runWorld(2) {
        joinedPair()
        val (first, second) = devices
        val gate = first.suspendAt(SyncCheckpoint.AfterStagedDelete, 1)
        drive.failNext(first.index, DriveOp.Create, DriveFault.CorruptUpload)

        val own = first.insertMovimiento(1_000)
        first.advanceUntilHeld(gate)
        val other = run(second) { insertMovimiento(2_000).also { backUpNow() } }
        gate.release()
        settleToIdle("the corrupt upload")

        devices.forEach { assertEquals(setOf(own, other), it.liveMovimientos().keys) }
        assertConverged()
      }

  @Test
  fun `a gate at a join step holds the joining device while the first one edits`() =
      runWorld(2) {
        associateFirst(Association.Seeds)
        val (first, second) = devices
        second.boot()
        second.linkAccount()
        val offer = second.inspect() as? AssociationInspection.Join ?: fail("no join was offered")
        val gate =
            second.suspendAt(SyncCheckpoint.AssociationStep(AssociationSteps.JOIN.first + 4), 1)

        val joining = second.association().join(offer.datasetId)
        second.advanceUntilHeld(gate)
        val edited = run(first) { insertMovimiento(3_000).also { backUpNow() } }
        gate.release()
        assertNotNull(joining.await())
        second.settleUntil("the joined dataset opens") { second.isGoogleOpen }
        second.foreground()
        settleToIdle("the join")

        assertEquals(3_000L, second.liveMovimientos()[edited])
        assertConverged()
      }

  @Test
  fun `a change created between the listing and the fold download is outside the fold and the cleanup`() =
      foreignChangeDuringCompaction(DriveOp.Download, writtenBeforeBase = true)

  @Test
  fun `a change created before the cleanup re-reads the base is outside the cleanup`() =
      foreignChangeDuringCompaction(DriveOp.Metadata, writtenBeforeBase = false)

  @Test
  fun `a call hook counts from arming and fires once`() =
      runWorld(2) {
        joinedPair()
        val first = this[0]
        first.insertMovimiento(1_000)
        first.backUpNow()
        first.advance(1.minutes)

        var fired = 0
        val listsBefore = first.view.calls.count { it == "list" }
        drive.onCall(first.index, DriveOp.List, 2) { fired++ }
        repeat(3) {
          first.backUpNow()
          first.advance(1.minutes)
        }

        assertEquals(1, fired)
        assertTrue(first.view.calls.count { it == "list" } - listsBefore >= 3)
      }

  @Test
  fun `the evidence of each delete names the device that made it and its own base`() =
      runWorld(2) {
        joinedPair()
        val (first, second) = devices
        first.tuning.thresholds = EAGER
        second.tuning.thresholds = EAGER
        devices.forEach { device ->
          repeat(4) {
            device.insertMovimiento(1_000L * (device.index + 1) + it)
            device.backUpNow()
            device.advance(1.minutes)
          }
        }
        settleToIdle("both compact")

        val deletes = drive.audit.filterIsInstance<DriveEvent.Deleted>()
        assertEquals(setOf(0, 1), deletes.map { it.device }.toSet(), "both devices deleted files")
        deletes.forEach { delete ->
          val evidence = assertNotNull(delete.evidence)
          assertEquals(delete.device, evidence.device, "delete #${delete.seq}")
          if (delete.id != evidence.stagedId) {
            val base =
                drive.audit.filterIsInstance<DriveEvent.Created>().single {
                  it.id == evidence.verifiedBase
                }
            assertEquals(delete.device, base.device, "the base that covers #${delete.seq}")
            assertContains(evidence.manifest, delete.id)
          }
        }
        SimInvariants(drive, SimModel()).checkDeletesProven()
        assertConverged()
      }

  @Test
  fun `a kill and a gate on one device both take effect`() =
      runWorld(2) {
        joinedPair()
        val (first, second) = devices
        first.tuning.thresholds = EAGER
        repeat(2) {
          first.insertMovimiento(1_000L + it)
          first.backUpNow()
          first.advance(1.minutes)
        }
        first.arm(KillPlan(SyncCheckpoint.AfterCleanupDelete, 1))
        val gate = first.suspendAt(SyncCheckpoint.AfterAcknowledge, 2)

        val own = first.insertMovimiento(3_000)
        launch(first) { backUpNow() }
        first.advanceUntilHeld(gate)
        val other = run(second) { insertMovimiento(4_000).also { backUpNow() } }
        val otherFile =
            drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == second.index }.id
        assertTrue(first.kills.isEmpty(), "the kill waits for the gate")
        gate.release()
        advance(2.minutes)
        settleToIdle("the release and the kill")

        assertEquals(listOf<SyncCheckpoint>(SyncCheckpoint.AfterCleanupDelete), first.kills)
        assertEquals(2, first.boots)
        assertOnlyALaterBaseDeletes(otherFile)
        devices.forEach { assertTrue(it.liveMovimientos().keys.containsAll(setOf(own, other))) }
        SimInvariants(drive, SimModel()).checkDeletesProven()
        assertConverged()
      }

  @Test
  fun `a gate released after its device was killed does nothing`() =
      runWorld(2) {
        joinedPair()
        val first = this[0]
        val gate = first.suspendAt(SyncCheckpoint.AfterAcknowledge, 1)
        val own = first.insertMovimiento(1_000)
        launch(first) { backUpNow() }
        first.advanceUntilHeld(gate)

        first.kill()
        gate.release()

        assertFalse(gate.isHeld)
        assertFalse(gate.isReleased, "the device was not waiting any more")
        first.restart()
        settleToIdle("the restart")
        assertEquals(setOf(own), first.liveMovimientos().keys)
        assertConverged()
      }

  @Test
  fun `a kill keeps what the disk held at the kill instant and drops what the dying process writes later`() =
      runWorld(2) {
        joinedPair()
        val first = this[0]
        val gate = first.suspendAt(SyncCheckpoint.AfterStage, 1)
        first.arm(KillPlan(SyncCheckpoint.AfterStage, 1))
        val kept = setOf(first.insertMovimiento(1_000), first.insertMovimiento(2_000))
        // Not backUpNow(): it restarts the device itself once the kill fires.
        launch(first) { inSession<SyncCoordinator>().backUpNow() }
        first.advanceUntilHeld(gate)

        gate.release()
        first.settleUntil("the kill fires") { first.killed }
        assertFailsWith<CancellationException> { first.insertMovimiento(3_000) }
        first.restart()
        settleToIdle("the restart")

        assertEquals(kept, first.liveMovimientos().keys)
        assertConverged()
      }

  @Test
  fun `a gate that is never released fails the test instead of hanging it`() {
    val failure =
        assertFailsWith<AssertionError> {
          runWorld(2) {
            joinedPair()
            val first = this[0]
            val gate = first.suspendAt(SyncCheckpoint.AfterStage, 1)
            first.insertMovimiento(1_000)
            first.advanceUntilHeld(gate)
          }
        }
    assertContains(failure.message.orEmpty(), "never released")
  }

  @Test
  fun `the delete checker catches a file the compacting device did not name in its manifest`() =
      runWorld(2) {
        joinedPair()
        val foreign = compactWithForeignChange(DriveOp.Download).foreign
        val invariants = SimInvariants(drive, SimModel())
        invariants.checkDeletesProven()

        this[0].view.delete(GRANT, foreign)

        val failure = assertFailsWith<AssertionError> { invariants.checkDeletesProven() }
        assertContains(failure.message.orEmpty(), foreign)
        assertContains(failure.message.orEmpty(), "manifest")
      }

  @Test
  fun `the delete checker catches a delete by a device that never verified a base`() =
      runWorld(2) {
        joinedPair()
        val (first, second) = devices
        first.insertMovimiento(1_000)
        first.backUpNow()
        val invariants = SimInvariants(drive, SimModel())
        invariants.checkDeletesProven()

        second.view.delete(GRANT, drive.files.keys.first())

        assertEquals(
            second.index,
            drive.audit.filterIsInstance<DriveEvent.Deleted>().single().device,
        )
        val failure = assertFailsWith<AssertionError> { invariants.checkDeletesProven() }
        assertContains(failure.message.orEmpty(), "no verified base")
      }

  /** Every delete of [file] is covered by a base written after the file, never by an older one. */
  private fun SimWorld.assertOnlyALaterBaseDeletes(file: String) {
    val created = drive.audit.filterIsInstance<DriveEvent.Created>()
    val fileSeq = created.single { it.id == file }.seq
    drive.audit
        .filterIsInstance<DriveEvent.Deleted>()
        .filter { it.id == file }
        .forEach { delete ->
          val cover = created.single { it.id == delete.evidence?.verifiedBase }
          assertTrue(cover.seq > fileSeq, "$file was deleted under a base written before it")
        }
  }

  private fun foreignChangeDuringCompaction(op: DriveOp, writtenBeforeBase: Boolean) =
      runWorld(2) {
        joinedPair()
        val first = this[0]

        val (foreign, auditAtArming) = compactWithForeignChange(op)

        val created = drive.audit.drop(auditAtArming).filterIsInstance<DriveEvent.Created>()
        val foreignEvent = created.single { it.id == foreign }
        val base = created.single {
          it.device == first.index && it.properties.kind == SyncFileKind.Base
        }
        assertEquals(writtenBeforeBase, foreignEvent.seq < base.seq, "where the change landed")
        assertFalse(
            foreign in DriveReader(drive).envelope(base).base?.manifest.orEmpty(),
            "the manifest of the base cannot name a file listed after it",
        )
        assertFalse(foreign in base.properties.supersedes)
        val deletes = drive.audit.drop(auditAtArming).filterIsInstance<DriveEvent.Deleted>()
        assertTrue(deletes.any { it.device == first.index }, "the compaction did delete files")
        assertTrue(deletes.none { it.id == foreign }, "the foreign change was not deleted")
        assertTrue(drive.hasFile(foreign))

        settleToIdle("the foreign change")
        assertOnlyALaterBaseDeletes(foreign)
        devices.forEach { assertTrue(7_000L in it.liveMovimientos().values, "device ${it.index}") }
        SimInvariants(drive, SimModel()).checkDeletesProven()
        assertConverged()
        checkNoFailures()
      }

  /**
   * Device 0 uploads until its next cycle compacts; a hook on its first call of [op] makes device 1
   * write a change meanwhile. Returns that change's file ID and how long Drive's audit was when the
   * hook was armed.
   */
  private suspend fun SimWorld.compactWithForeignChange(op: DriveOp): ForeignRun {
    val (first, second) = devices
    second.tuning.thresholds = QUIET
    first.tuning.thresholds = EAGER
    repeat(2) {
      first.insertMovimiento(1_000L + it)
      first.backUpNow()
      first.advance(1.minutes)
    }
    val auditBefore = drive.audit.size
    var arrived = false
    drive.onCall(first.index, op, 1) {
      arrived = true
      run(second) {
        insertMovimiento(7_000)
        backUpNow()
        settle()
      }
    }
    first.insertMovimiento(1_002)
    first.backUpNow()
    first.advance(1.minutes)
    check(arrived) { "the call hook never ran" }
    val foreign =
        drive.audit
            .drop(auditBefore)
            .filterIsInstance<DriveEvent.Created>()
            .single { it.device == second.index }
            .id
    return ForeignRun(foreign, auditBefore)
  }

  private suspend fun SimWorld.joinedPair() {
    associateFirst(Association.Seeds)
    join(1)
    settleToIdle("the join")
    devices.forEach { it.tuning.thresholds = QUIET }
  }

  private suspend fun SimWorld.assertConverged() {
    val hashes = localHashes()
    assertEquals(1, hashes.toSet().size, "every device hashes alike: $hashes")
    assertEquals(hashes.first(), driveHash(), "Drive merges to the devices' hash")
  }
}
