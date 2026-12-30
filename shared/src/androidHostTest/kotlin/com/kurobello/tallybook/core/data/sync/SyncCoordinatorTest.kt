package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereEvidence
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.GuestEraseCheck
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private class RecordingFailures : DataFailureReporter {
  val failures = mutableListOf<Pair<DataOperation, Throwable>>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += operation to cause
  }
}

private class CountingCompaction : CompactionHook {
  val calls = mutableListOf<String>()

  override suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus {
    calls += "cleanUp"
    return SyncStatus.UpToDate(CYCLE_NOW)
  }

  override suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus {
    calls += "compact"
    return SyncStatus.UpToDate(CYCLE_NOW)
  }
}

private val LOWER = checkNotNull(DatasetId.parse("dataset-0"))

private suspend fun Rig.holdLowerDataset() {
  repeat(ConvergenceBlock.HOLD_STREAK) { h.stateStore.recordConvergenceBlock(LOWER) }
  h.audited.listedOnly += listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)
}

private class CountingGuestErase : GuestEraseCheck {
  var calls = 0

  override fun cycleCompleted() {
    calls++
  }
}

/** A coordinator over a real file-backed dataset, a fake Drive and the test scheduler's clock. */
@OptIn(ExperimentalCoroutinesApi::class)
private class Rig(val h: CycleHarness, private val test: TestScope) {
  val jobs = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
  val connectivity = MutableStateFlow(true)
  val failures = RecordingFailures()
  val guestErase = CountingGuestErase()
  val erasureGate = ErasureGate()
  val session = SyncSession(jobs, "subject-A", erasureGate) { epoch }
  var epoch: Long? = 1L
  lateinit var coordinator: SyncCoordinator
  private var edits = 0
  private var primed = false

  init {
    h.wall.elapsed = { test.testScheduler.currentTime.milliseconds }
    h.sessionGuard = session::isCurrent
    session.pin()
  }

  val kinds: List<SyncFileKind>
    get() = h.audited.createdKinds()

  /** Cycle listings: the one that follows each upload is not the start of a cycle. */
  val lists: Int
    get() = h.audited.count("list") - h.audited.count("create")

  /**
   * The first token check crosses to the HTTP engine's real threads, which virtual time cannot wait
   * for; one check up front caches the verified token for the rest of the test.
   */
  private suspend fun primeToken() {
    if (primed) return
    primed = true
    h.run(CycleMode.CheckOnly)
    h.audited.log.clear()
  }

  suspend fun open(): SyncCoordinator {
    primeToken()
    coordinator =
        SyncCoordinator(
            cycle = h.cycle(),
            stateStore = h.stateStore,
            sources = SyncSources(connectivity, h.stateStore.changes()),
            session = session,
            clock = h.wall,
            reporting = SyncReporting(h.telemetry, failures),
            guestErase = guestErase,
        )
    coordinator.onOpen()
    test.runCurrent()
    return coordinator
  }

  fun edit(id: String = "mov-${++edits}") {
    h.fixture.write(movimientoAggregate(id, ownStamp(++edits)))
  }

  /** Lets [duration] of virtual time pass, running everything due at its end. */
  fun passes(duration: Duration) {
    test.advanceTimeBy(duration)
    test.runCurrent()
  }

  fun foreground() {
    coordinator.onForeground()
    test.runCurrent()
  }

  fun background() {
    coordinator.onBackground()
    test.runCurrent()
  }

  fun connectivity(available: Boolean) {
    connectivity.value = available
    test.runCurrent()
  }

  /** One row published as the first base at virtual time zero, the log cleared. */
  suspend fun baseline() {
    edit("baseline")
    open()
    foreground()
    assertEquals(listOf(SyncFileKind.Base), kinds)
    h.audited.log.clear()
  }

  fun close() {
    jobs.cancel()
  }
}

private fun coordinatorTest(block: suspend Rig.(TestScope) -> Unit) = withCycle { h ->
  runTest {
    val rig = Rig(h, this)
    try {
      rig.block(this)
    } finally {
      rig.close()
    }
  }
}

class SyncCoordinatorTest {

  @Test
  fun `a freshly opened dataset uploads its first base on foreground without any edit`() =
      coordinatorTest {
        open()

        foreground()

        assertEquals(listOf(SyncFileKind.Base), kinds)
        assertIs<SyncStatus.UpToDate>(coordinator.status.value)
      }

  @Test
  fun `a repository write wakes the debounce and a cycle follows five seconds later`() =
      coordinatorTest {
        edit()
        open()
        edit()

        passes(4.seconds + 900.milliseconds)
        assertEquals(0, lists)

        passes(200.milliseconds)
        assertEquals(1, lists)
        assertEquals(listOf(SyncFileKind.Base), kinds)
      }

  @Test
  fun `a burst of edits coalesces into one cycle`() = coordinatorTest {
    open()
    repeat(6) {
      edit()
      passes(1.seconds)
    }
    assertEquals(0, lists)

    passes(5.seconds)

    assertEquals(1, lists)
    assertEquals(listOf(SyncFileKind.Base), kinds)
  }

  @Test
  fun `triggers during a cycle schedule exactly one more`() = coordinatorTest { scope ->
    edit()
    open()
    val gate = CompletableDeferred<Unit>()
    h.audited.onCreate = { gate.await() }
    foreground()
    assertEquals(SyncStatus.BackingUp, coordinator.status.value)

    repeat(3) { foreground() }
    val first = scope.async { coordinator.backUpNow() }
    val second = scope.async { coordinator.backUpNow() }
    background()
    gate.complete(Unit)
    passes(1.seconds)

    assertEquals(2, lists)
    assertIs<SyncStatus.UpToDate>(first.await())
    assertEquals(first.await(), second.await())
  }

  @Test
  fun `the throttle holds a second change upload and runs it at the window end`() =
      coordinatorTest {
        baseline()
        passes(10.seconds)
        edit()

        passes(4.minutes + 49.seconds)
        assertEquals(listOf(SyncFileKind.Base), kinds)
        assertEquals(0, lists)

        passes(2.seconds)
        assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
        assertEquals(1, lists)
      }

  @Test
  fun `a held foreground only checks and the change still publishes at the window end`() =
      coordinatorTest {
        baseline()
        passes(10.seconds)
        edit()
        passes(10.seconds)

        foreground()

        assertEquals(1, lists)
        assertEquals(listOf(SyncFileKind.Base), kinds)
        passes(5.minutes)
        assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
      }

  @Test
  fun `ON_STOP and Back up now bypass the throttle`() = coordinatorTest {
    baseline()
    passes(70.seconds)
    edit()
    passes(1.seconds)

    background()
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)

    passes(10.seconds)
    edit()
    passes(10.seconds)
    assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change, SyncFileKind.Change), kinds)
  }

  @Test
  fun `ON_STOP never compacts but a full cycle cleans up`() = coordinatorTest {
    val hook = CountingCompaction()
    h.compaction = hook
    baseline()
    h.fixture.database.syncQueries.insertCleanup("old-file")
    passes(70.seconds)
    edit()
    passes(1.seconds)

    background()

    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
    assertEquals(emptyList(), hook.calls)
    coordinator.backUpNow()
    assertEquals(listOf("cleanUp"), hook.calls)
  }

  @Test
  fun `ON_STOP when clean runs nothing`() = coordinatorTest {
    baseline()
    passes(2.minutes)

    background()

    assertEquals(0, lists)
  }

  @Test
  fun `a dataset right after association with no verified base flushes on ON_STOP`() =
      coordinatorTest {
        edit()
        open()
        assertNull(h.stateStore.read()?.verifiedBaseFileId)

        background()

        assertEquals(listOf(SyncFileKind.Base), kinds)
        assertNotNull(h.stateStore.read()?.verifiedBaseFileId)
      }

  @Test
  fun `ten connectivity flips on a clean recently listed dataset make no Drive call`() =
      coordinatorTest {
        baseline()

        repeat(10) {
          connectivity(false)
          connectivity(true)
        }

        assertEquals(emptyList(), h.audited.log)
      }

  @Test
  fun `a connectivity flip runs a cycle for a dirty dataset`() = coordinatorTest {
    baseline()
    passes(10.seconds)
    edit()
    passes(10.seconds)

    connectivity(false)
    connectivity(true)

    assertEquals(1, lists)
    assertEquals(listOf(SyncFileKind.Base), kinds)
  }

  @Test
  fun `a connectivity flip runs a cycle after one that ended offline`() = coordinatorTest {
    edit()
    open()
    h.audited.failAlways("list", GoogleApiError.Network)
    foreground()
    assertEquals(SyncStatus.Offline, coordinator.status.value)
    h.audited.failAlways("list", null)
    h.audited.log.clear()

    connectivity(false)
    connectivity(true)

    assertEquals(1, lists)
    assertIs<SyncStatus.UpToDate>(coordinator.status.value)
  }

  @Test
  fun `a connectivity flip runs a cycle when the last listing is stale`() = coordinatorTest {
    baseline()
    passes(6.minutes)

    connectivity(false)
    connectivity(true)

    assertEquals(1, lists)
  }

  @Test
  fun `a connectivity flip before any listing of this process runs a cycle`() = coordinatorTest {
    edit()
    h.run()
    h.audited.log.clear()
    open()

    connectivity(false)
    connectivity(true)

    assertEquals(1, lists)
  }

  @Test
  fun `edit then ON_STOP then edit then ON_STOP within 60 seconds of an upload makes one change`() =
      coordinatorTest {
        baseline()
        passes(10.seconds)
        edit("first-edit")
        passes(1.seconds)
        background()
        passes(9.seconds)
        edit("second-edit")
        passes(1.seconds)
        background()

        passes(38.seconds)
        assertEquals(listOf(SyncFileKind.Base), kinds)

        passes(2.seconds)
        assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
        assertEquals(setOf("first-edit", "second-edit"), changedMovimientos())
        assertEquals(emptySet(), h.fixture.outbox())
        assertEquals(1, lists)
      }

  @Test
  fun `ON_STOP more than 60 seconds after the last upload publishes at once`() = coordinatorTest {
    baseline()
    passes(70.seconds)
    edit()
    passes(1.seconds)

    background()

    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
  }

  @Test
  fun `an earlier cycle cancels the 60 second mark`() = coordinatorTest {
    baseline()
    passes(10.seconds)
    edit()
    passes(1.seconds)
    background()
    passes(10.seconds)
    assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())
    h.audited.log.clear()

    passes(2.minutes)

    assertEquals(emptyList(), h.audited.log)
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
  }

  @Test
  fun `a paused coordinator ignores change network and background triggers`() = coordinatorTest {
    baseline()
    h.stateStore.pause(SyncPause.TooLarge)
    passes(70.seconds)

    edit()
    passes(10.seconds)
    connectivity(false)
    connectivity(true)
    background()
    passes(6.minutes)

    assertEquals(emptyList(), h.audited.log)
    assertEquals(SyncPause.TooLarge, h.stateStore.read()?.pause)
  }

  @Test
  fun `Back up now re-evaluates a pause`() = coordinatorTest {
    baseline()
    h.stateStore.pause(SyncPause.TooLarge)
    edit()

    val result = coordinator.backUpNow()

    assertIs<SyncStatus.UpToDate>(result)
    assertNull(h.stateStore.read()?.pause)
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
  }

  @Test
  fun `foreground re-evaluates a check date pause`() = foregroundReEvaluates(SyncPause.CheckDate)

  @Test
  fun `foreground re-evaluates a drive full pause`() = foregroundReEvaluates(SyncPause.DriveFull)

  @Test
  fun `foreground re-evaluates a backups missing pause`() =
      foregroundReEvaluates(SyncPause.BackupsMissing)

  @Test
  fun `foreground re-evaluates an update required pause`() =
      foregroundReEvaluates(SyncPause.UpdateRequired)

  @Test
  fun `foreground re-evaluates a choice required pause`() =
      foregroundReEvaluates(SyncPause.ChoiceRequired)

  @Test
  fun `foreground only looks for a marker under a could not verify pause`() =
      foregroundLooksForMarkersOnly(SyncPause.CouldNotVerify)

  @Test
  fun `foreground only looks for a marker under a too large pause`() =
      foregroundLooksForMarkersOnly(SyncPause.TooLarge)

  @Test
  fun `Back up now clears a could not verify pause`() = backUpNowClears(SyncPause.CouldNotVerify)

  @Test fun `Back up now clears a too large pause`() = backUpNowClears(SyncPause.TooLarge)

  @Test
  fun `markers only keeps the pause, the sync tables and the guest check as they were`() {
    listOf(SyncPause.TooLarge, SyncPause.CouldNotVerify).forEach { pause ->
      coordinatorTest {
        edit()
        open()
        assertIs<SyncStatus.UpToDate>(h.run())
        h.stateStore.pause(pause)
        h.stateStore.quarantine("q-1", QuarantineReason.DigestMismatch)
        val ahead = ChangeStamp.of((CYCLE_NOW + 1.hours).toEpochMilliseconds(), 0, OWN_NODE).value
        h.fixture.write(movimientoAggregate("mov-ahead", ahead))
        val before = syncTables()
        h.audited.log.clear()
        passes(6.minutes)

        foreground()

        assertEquals(listOf("list"), h.audited.log, "$pause")
        assertEquals(pause.toStatus(), coordinator.status.value)
        assertEquals(before, syncTables(), "no state row changes")
        assertEquals(ahead, h.fixture.stamps().getValue("movimiento:mov-ahead"), "no repair")
        assertEquals(0, guestErase.calls)
        assertEquals(1, kinds.size, "nothing is uploaded")
        assertEquals(emptyList(), h.erasures)

        foreground()
        passes(4.minutes)
        foreground()
        assertEquals(listOf("list"), h.audited.log, "throttled to once per five minutes")

        passes(2.minutes)
        foreground()
        assertEquals(listOf("list", "list"), h.audited.log)
        assertEquals(before, syncTables())
      }
    }
  }

  @Test
  fun `markers only that finds a marker stops and leaves the pause persisted`() = coordinatorTest {
    edit()
    open()
    assertIs<SyncStatus.UpToDate>(h.run())
    h.stateStore.pause(SyncPause.TooLarge)
    h.audited.markers["marker-1"] =
        SyncFile.EraseMarker("marker-1", setOf(h.owner.id), CYCLE_NOW, "Tablet")
    h.audited.log.clear()

    foreground()

    assertEquals(SyncStatus.ErasedElsewhere, coordinator.status.value)
    assertEquals(
        listOf(ErasedElsewhereEvidence(h.owner, setOf(h.owner.id), "Tablet")),
        h.erasures,
    )
    assertEquals(SyncPause.TooLarge, h.stateStore.read()?.pause)
    assertEquals(0, guestErase.calls)
    assertEquals(1, h.audited.count("list"))
  }

  @Test
  fun `markers only that fails leaves the failure row, the streak telemetry and the shown pause`() =
      coordinatorTest {
        edit()
        open()
        assertIs<SyncStatus.UpToDate>(h.run())
        h.stateStore.pause(SyncPause.TooLarge)
        repeat(REPEATED_FAILURE_STREAK - 1) { h.stateStore.recordFailure("permission_denied") }
        passes(6.minutes)
        h.audited.failAlways("list", GoogleApiError.PermissionDenied)

        foreground()

        assertEquals(REPEATED_FAILURE_STREAK - 1, h.stateStore.read()?.failure?.streak)
        assertEquals(emptyList(), h.telemetry.events)
        assertEquals(SyncStatus.TooLarge, coordinator.status.value)
        assertEquals(SyncPause.TooLarge, h.stateStore.read()?.pause)
      }

  @Test
  fun `markers only that succeeds does not clear a failure row`() = coordinatorTest {
    edit()
    open()
    assertIs<SyncStatus.UpToDate>(h.run())
    h.stateStore.pause(SyncPause.TooLarge)
    h.stateStore.recordFailure("permission_denied")
    passes(6.minutes)

    foreground()

    assertEquals(1, h.stateStore.read()?.failure?.streak)
    assertEquals(SyncStatus.TooLarge, coordinator.status.value)
  }

  @Test
  fun `a held pause that foreground did not clear is cleared by Back up now`() = coordinatorTest {
    edit()
    open()
    assertIs<SyncStatus.UpToDate>(h.run())
    h.stateStore.pause(SyncPause.TooLarge)
    passes(6.minutes)
    foreground()

    assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())

    assertNull(h.stateStore.read()?.pause)
  }

  private suspend fun Rig.syncTables() =
      h.stateStore.readTransaction {
        listOf(current(), quarantined(), appliedFiles(), outboxSize(), cleanupIds())
      }

  private fun foregroundReEvaluates(pause: SyncPause) = coordinatorTest {
    baseline()
    h.stateStore.pause(pause)

    foreground()

    assertNull(h.stateStore.read()?.pause)
    assertEquals(1, lists)
  }

  private fun foregroundLooksForMarkersOnly(pause: SyncPause) = coordinatorTest {
    baseline()
    h.stateStore.pause(pause)
    passes(6.minutes)

    foreground()
    foreground()

    assertEquals(listOf("list"), h.audited.log)
    assertEquals(pause, h.stateStore.read()?.pause)
    assertEquals(pause.toStatus(), coordinator.status.value)
  }

  private fun backUpNowClears(pause: SyncPause) = coordinatorTest {
    baseline()
    h.stateStore.pause(pause)

    assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())

    assertNull(h.stateStore.read()?.pause)
  }

  @Test
  fun `a pause that still holds is set again by the cycle`() = coordinatorTest {
    baseline()
    h.stateStore.pause(SyncPause.CheckDate)
    h.audited.serverTime = CYCLE_NOW + 60.minutes

    foreground()

    assertEquals(SyncStatus.CheckDate, coordinator.status.value)
    assertEquals(SyncPause.CheckDate, h.stateStore.read()?.pause)
  }

  @Test
  fun `drive full resumes on connectivity and foreground but not on edits`() = coordinatorTest {
    edit()
    open()
    h.audited.failOnce("create", GoogleApiError.StorageFull)
    foreground()
    assertEquals(SyncStatus.DriveFull, coordinator.status.value)
    assertEquals(SyncPause.DriveFull, h.stateStore.read()?.pause)
    h.audited.log.clear()

    edit()
    passes(10.seconds)
    background()
    assertEquals(emptyList(), h.audited.log)

    connectivity(false)
    connectivity(true)

    assertIs<SyncStatus.UpToDate>(coordinator.status.value)
    assertNull(h.stateStore.read()?.pause)
    assertEquals(listOf(SyncFileKind.Base), kinds)
  }

  @Test
  fun `drive full also resumes on foreground`() = coordinatorTest {
    edit()
    open()
    h.audited.failOnce("create", GoogleApiError.StorageFull)
    foreground()
    assertEquals(SyncStatus.DriveFull, coordinator.status.value)

    foreground()

    assertIs<SyncStatus.UpToDate>(coordinator.status.value)
  }

  @Test
  fun `a drive full that persists pauses again on connectivity`() = coordinatorTest {
    edit()
    open()
    h.audited.failAlways("create", GoogleApiError.StorageFull)
    foreground()

    connectivity(false)
    connectivity(true)

    assertEquals(SyncStatus.DriveFull, coordinator.status.value)
    assertEquals(SyncPause.DriveFull, h.stateStore.read()?.pause)
  }

  @Test
  fun `session close cancels an in-flight cycle and its waiters`() = coordinatorTest { scope ->
    edit()
    open()
    h.audited.onCreate = { awaitCancellation() }
    foreground()
    val waiting = scope.async { runCatching { coordinator.backUpNow() } }
    passes(1.seconds)

    close()
    passes(1.seconds)

    assertTrue(waiting.await().exceptionOrNull() is CancellationException)
    assertEquals(emptyList(), kinds)
    assertNotNull(h.stateStore.read()?.staged)
  }

  @Test
  fun `no Drive call per mutation while the device is offline`() = coordinatorTest {
    baseline()
    connectivity(false)

    repeat(3) {
      edit()
      passes(10.seconds)
    }
    passes(6.minutes)
    background()

    assertEquals(emptyList(), h.audited.log)
    assertEquals(SyncStatus.Offline, coordinator.status.value)

    connectivity(true)

    assertEquals(1, lists)
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
  }

  @Test
  fun `Back up now runs even when the platform says offline`() = coordinatorTest {
    baseline()
    connectivity(false)
    edit()

    assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())

    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), kinds)
  }

  @Test
  fun `a closed session runs no cycle and Back up now answers with the status`() = coordinatorTest {
    edit()
    open()
    epoch = null

    val result = coordinator.backUpNow()

    assertEquals(SyncStatus.Pending, result)
    assertEquals(emptyList(), h.audited.log)
  }

  @Test
  fun `a session bumped during a cycle never creates the file`() = coordinatorTest {
    edit()
    open()
    h.atCheckpoint = { if (it == SyncCheckpoint.AfterStage) epoch = 2L }

    foreground()

    assertEquals(SyncStatus.Pending, coordinator.status.value)
    assertEquals(emptyList(), kinds)
    assertNotNull(h.stateStore.read()?.staged)
  }

  @Test
  fun `the same non-retryable failure three times reports once and a success ends the streak`() =
      coordinatorTest {
        edit()
        open()
        h.audited.failAlways("list", GoogleApiError.PermissionDenied)

        repeat(2) { coordinator.backUpNow() }
        assertEquals(emptyList(), h.telemetry.events)
        assertEquals(2, h.stateStore.read()?.failure?.streak)

        assertEquals(
            SyncStatus.Failed("permission_denied", retryable = false),
            coordinator.backUpNow(),
        )
        coordinator.backUpNow()

        val event = h.telemetry.events.single()
        assertEquals(SyncEventKey.REPEATED_FAILURE, event.key)
        assertEquals(SyncReasonCode.PERMISSION_DENIED, event.reason)
        assertEquals(mapOf(SyncCountKey.FAILURE_STREAK to 3), event.counts)

        h.audited.failAlways("list", null)
        assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())
        assertNull(h.stateStore.read()?.failure)
      }

  @Test
  fun `a retryable failure does not count toward the streak`() = coordinatorTest {
    edit()
    open()
    h.audited.failAlways("list", GoogleApiError.Transient)

    repeat(4) { coordinator.backUpNow() }

    assertNull(h.stateStore.read()?.failure)
    assertEquals(emptyList(), h.telemetry.events)
  }

  @Test
  fun `a local storage failure inside a cycle is reported and the loop survives`() =
      coordinatorTest {
        edit()
        open()
        h.audited.onCreate = { error("disk is full") }

        val failed = coordinator.backUpNow()

        assertEquals(SyncStatus.Failed("local_storage", retryable = true), failed)
        assertEquals(DataOperation.SYNC_CYCLE, failures.failures.single().first)
        h.audited.onCreate = {}
        assertIs<SyncStatus.UpToDate>(coordinator.backUpNow())
      }

  @Test
  fun `Back up again forgets the verified base and uploads a fresh one`() = coordinatorTest {
    baseline()
    h.audited.stored.clear()
    h.stateStore.pause(SyncPause.BackupsMissing)

    val result = coordinator.backUpAgain()

    assertIs<SyncStatus.UpToDate>(result)
    assertEquals(listOf(SyncFileKind.Base), kinds)
    assertNull(h.stateStore.read()?.pause)
  }

  @Test
  fun `status starts as pending for a dataset with no verified base`() = coordinatorTest {
    open()
    assertEquals(SyncStatus.Pending, coordinator.status.value)
  }

  @Test
  fun `status starts as up to date for a clean dataset and as the pause for a paused one`() =
      coordinatorTest {
        edit()
        assertIs<SyncStatus.UpToDate>(h.run())
        open()
        val published = checkNotNull(h.stateStore.read()?.lastPublishAt)
        assertEquals(SyncStatus.UpToDate(published), coordinator.status.value)

        h.stateStore.pause(SyncPause.DriveFull)
        open()
        assertEquals(SyncStatus.DriveFull, coordinator.status.value)
      }

  @Test
  fun `an edit turns an up to date status into pending once the debounce settles`() =
      coordinatorTest {
        baseline()
        assertIs<SyncStatus.UpToDate>(coordinator.status.value)

        edit()
        passes(6.seconds)

        assertEquals(SyncStatus.Pending, coordinator.status.value)
      }

  @Test
  fun `the first foreground of a recently published dataset only checks`() = coordinatorTest {
    baseline()
    passes(10.seconds)
    edit()
    passes(10.seconds)

    foreground()

    assertEquals(listOf(SyncFileKind.Base), kinds)
    assertEquals(1, lists)
  }

  @Test
  fun `a cycle that uploaded asks the guest erase check once and a failed one does not`() =
      coordinatorTest {
        edit()
        open()
        h.audited.failAlways("list", GoogleApiError.Network)
        foreground()
        assertEquals(0, guestErase.calls)

        h.audited.failAlways("list", null)
        foreground()

        assertNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertEquals(1, guestErase.calls)
      }

  @Test
  fun `a held cycle that published and acknowledged asks the guest erase check`() =
      coordinatorTest {
        edit()
        open()
        holdLowerDataset()

        foreground()

        assertEquals(SyncStatus.ConvergenceBlocked, coordinator.status.value)
        assertEquals(0, h.stateStore.readTransaction { outboxSize() })
        assertEquals(1, guestErase.calls)
      }

  @Test
  fun `a held cycle that needs a newer app and published asks the guest erase check`() =
      coordinatorTest {
        edit()
        open()
        holdLowerDataset()
        h.newerAppWinners = setOf(LOWER)

        foreground()

        assertEquals(SyncStatus.UpdateRequired, coordinator.status.value)
        assertNull(h.stateStore.read()?.pause)
        assertEquals(1, guestErase.calls)
      }

  @Test
  fun `a held cycle whose upload failed does not ask the guest erase check`() = coordinatorTest {
    edit()
    open()
    holdLowerDataset()
    h.audited.failAlways("create", GoogleApiError.Transient)

    foreground()

    assertIs<SyncStatus.Failed>(coordinator.status.value)
    assertEquals(0, guestErase.calls)
  }

  @Test
  fun `a coordinator opened over a persisted hold asks the guest erase check only after a cycle`() =
      coordinatorTest {
        edit()
        assertIs<SyncStatus.UpToDate>(h.run())
        holdLowerDataset()

        open()

        assertEquals(SyncStatus.ConvergenceBlocked, coordinator.status.value)
        assertEquals(0, guestErase.calls)

        coordinator.backUpNow()

        assertEquals(1, guestErase.calls)
      }

  @Test
  fun `an update required pause of the dataset does not ask the guest erase check`() =
      coordinatorTest {
        edit()
        open()
        h.audited.listedOnly +=
            listedFile("newer-base", kind = SyncFileKind.Base, formatVersion = 99)

        foreground()

        assertEquals(SyncStatus.UpdateRequired, coordinator.status.value)
        assertEquals(SyncPause.UpdateRequired, h.stateStore.read()?.pause)
        assertEquals(0, guestErase.calls)
      }

  @Test
  fun `Back up now fetches an unreadable file once more but foreground does not`() =
      coordinatorTest {
        baseline()
        ForeignWriter(h.audited).change("chg-bad", movimientoAggregate("mov-bad", foreignStamp(5)))
        h.audited.stored["chg-bad"] =
            StoredFile(h.audited.stored.getValue("chg-bad").properties, byteArrayOf(7))
        h.stateStore.quarantine("chg-declined", QuarantineReason.Declined)
        passes(10.seconds)
        foreground()
        assertEquals(
            mapOf("chg-bad" to QuarantineReason.DigestMismatch),
            h.stateStore.quarantined() - "chg-declined",
        )
        val fetched = h.audited.count("download")

        foreground()
        assertEquals(fetched, h.audited.count("download"))

        coordinator.backUpNow()

        assertTrue(h.audited.count("download") > fetched)
        assertEquals(QuarantineReason.Declined, h.stateStore.quarantined()["chg-declined"])
      }

  @Test
  fun `the first applying cycle of a session fetches quarantined files again, later ones do not`() =
      coordinatorTest {
        edit("baseline")
        val writer = ForeignWriter(h.audited)
        writer.change("chg-old", movimientoAggregate("mov-old", foreignStamp(5)))
        h.stateStore.quarantine("chg-old", QuarantineReason.DecodeFailed)
        h.stateStore.quarantine("chg-declined", QuarantineReason.Declined)
        open()

        foreground()

        assertTrue("movimiento:mov-old" in h.fixture.stamps())
        assertEquals(
            mapOf("chg-declined" to QuarantineReason.Declined),
            h.stateStore.quarantined(),
        )

        writer.change("chg-new", movimientoAggregate("mov-new", foreignStamp(6)))
        h.stateStore.quarantine("chg-new", QuarantineReason.DecodeFailed)
        passes(10.seconds)
        foreground()

        assertEquals(QuarantineReason.DecodeFailed, h.stateStore.quarantined()["chg-new"])
        assertTrue("movimiento:mov-new" !in h.fixture.stamps())
      }

  @Test
  fun `a cycle that backed up everything but left a file of another device unread says so`() =
      coordinatorTest {
        baseline()
        ForeignWriter(h.audited).change("chg-bad", movimientoAggregate("mov-bad", foreignStamp(5)))
        h.audited.stored["chg-bad"] =
            StoredFile(h.audited.stored.getValue("chg-bad").properties, byteArrayOf(7))
        passes(10.seconds)
        val erasesAsked = guestErase.calls

        val status = coordinator.backUpNow()

        assertEquals(SyncStatus.SomeFilesUnreadable(1), status)
        assertEquals(status, coordinator.status.value)
        assertEquals(erasesAsked + 1, guestErase.calls)
      }

  @Test
  fun `a joined device holds the ON_STOP flush after its own change like one with a base`() =
      coordinatorTest {
        ForeignWriter(h.audited)
            .base("base-f", listOf(movimientoAggregate("mov-f", foreignStamp(1))))
        edit("first-edit")
        open()
        foreground()
        val changes = { kinds.count { it == SyncFileKind.Change } }
        assertEquals(1, changes())
        assertNull(h.stateStore.read()?.verifiedBaseFileId)
        passes(10.seconds)
        edit("second-edit")
        passes(1.seconds)
        background()

        passes(48.seconds)
        assertEquals(1, changes())

        passes(2.seconds)
        assertEquals(2, changes())
      }

  // ---- the erasure gate --------------------------------------------------------------------

  @Test
  fun `a gated account starts no cycle from any trigger`() = coordinatorTest {
    val hook = CountingCompaction()
    h.compaction = hook
    baseline()
    val published = kinds
    passes(2.minutes)
    edit()
    erasureGate.hold("subject-A")

    foreground()
    background()
    connectivity(false)
    connectivity(true)
    passes(10.minutes)
    coordinator.backUpNow()

    assertEquals(published, kinds)
    assertEquals(emptyList(), h.audited.log)
    assertEquals(emptyList(), hook.calls)
  }

  @Test
  fun `a cycle paused between the stage and the create sees the gate and creates nothing`() =
      coordinatorTest {
        edit()
        open()
        h.atCheckpoint = { if (it == SyncCheckpoint.AfterStage) erasureGate.hold("subject-A") }

        foreground()

        assertEquals(SyncStatus.Pending, coordinator.status.value)
        assertEquals(emptyList(), kinds)
        assertNotNull(h.stateStore.read()?.staged)
      }

  @Test
  fun `the cycle publishes again once the gate is released`() = coordinatorTest {
    edit()
    open()
    erasureGate.hold("subject-A")
    foreground()
    assertEquals(emptyList(), kinds)

    erasureGate.release("subject-A")
    foreground()

    assertEquals(listOf(SyncFileKind.Base), kinds)
  }

  @Test
  fun `another account's gate does not stop this coordinator`() = coordinatorTest {
    edit()
    open()
    erasureGate.hold("subject-B")

    foreground()

    assertEquals(listOf(SyncFileKind.Base), kinds)
  }

  private fun Rig.changedMovimientos(): Set<String> =
      h.audited.stored.values
          .filter { it.properties.kind == SyncFileKind.Change }
          .flatMap { file ->
            val expectation =
                SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, file.properties.sha256)
            val decoded =
                assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation))
            decoded.envelope.aggregates.map { it.key.id }
          }
          .toSet()
}
