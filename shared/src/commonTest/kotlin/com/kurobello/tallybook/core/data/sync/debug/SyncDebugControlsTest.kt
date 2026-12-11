package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.dataset.AssociationSteps
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncOutcome
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

internal class RecordingDebugLog : SyncDebugLog {
  val lines = mutableListOf<String>()

  override fun line(text: String) {
    lines += text
  }
}

private val AllCheckpoints: List<SyncCheckpoint> =
    CycleDelayableCheckpoints + AssociationDelayableCheckpoints + ErasureDelayableCheckpoints

internal class SyncDebugControlsTest {
  private val controls = SyncDebugControls()
  private val log = RecordingDebugLog()

  @Test
  fun tuningIsTheProductionOneUntilSomethingIsOverridden() {
    val tuning = DebugCompactionTuning(controls)

    assertEquals(CompactionThresholds.Default, tuning.thresholds)
    assertFalse(tuning.forceHashMismatch)
  }

  @Test
  fun overridesReachTheTuningAndResetRestoresProduction() {
    val tuning = DebugCompactionTuning(controls)

    controls.update { it.copy(changeThreshold = 3, forceHashMismatch = true) }
    assertEquals(3, tuning.thresholds.changeCount)
    assertTrue(tuning.forceHashMismatch)

    controls.update { it.copy(compactNow = true) }
    assertEquals(1, tuning.thresholds.changeCount)

    controls.reset()
    assertEquals(CompactionThresholds.Default, tuning.thresholds)
    assertFalse(tuning.forceHashMismatch)
  }

  @Test
  fun aCheckpointIsHeldOnlyAtTheArmedPointAndForTheArmedTime() = runTest {
    val pauses = mutableListOf<Duration>()
    val checkpoints = DebugSyncCheckpoints(controls, log) { pauses += it }
    controls.update { it.copy(delayAt = SyncCheckpoint.AfterCreate, delay = 30.seconds) }

    checkpoints.reached(SyncCheckpoint.AfterStage)
    checkpoints.reached(SyncCheckpoint.AfterCreate)

    assertEquals(listOf(30.seconds), pauses)
    assertEquals(
        listOf(
            "sync:checkpoint:after_stage",
            "sync:checkpoint:after_create",
            "sync:debug:delay.start:after_create:30s",
            "sync:debug:delay.end:after_create",
        ),
        log.lines,
    )
  }

  @Test
  fun nothingIsHeldWhenNoDelayIsArmed() = runTest {
    val pauses = mutableListOf<Duration>()
    val checkpoints = DebugSyncCheckpoints(controls, log) { pauses += it }

    (AllCheckpoints + SyncCheckpoint.AssociationStep(2)).forEach { checkpoints.reached(it) }

    assertEquals(emptyList(), pauses)
  }

  @Test
  fun aCompactionOnlyDelayWaitsForTheCompactionToStartAndEndsWithTheCycle() = runTest {
    val pauses = mutableListOf<Duration>()
    val checkpoints = DebugSyncCheckpoints(controls, log) { pauses += it }
    val telemetry = LoggingSyncTelemetry(SyncTelemetry.None, log, controls)
    controls.update { it.copy(delayAt = SyncCheckpoint.AfterStage, delayOnlyInCompaction = true) }

    checkpoints.reached(SyncCheckpoint.AfterStage)
    assertEquals(emptyList(), pauses)

    telemetry.breadcrumb(SyncBreadcrumb.CompactionStart(files = 4))
    checkpoints.reached(SyncCheckpoint.AfterStage)
    assertEquals(1, pauses.size)

    telemetry.breadcrumb(SyncBreadcrumb.CycleEnd(SyncStep.COMPACT, SyncOutcome.UP_TO_DATE))
    checkpoints.reached(SyncCheckpoint.AfterStage)
    assertEquals(1, pauses.size)
  }

  @Test
  fun telemetryLinesCarryOnlyCodesAndCountsAndTheRealTelemetryStillHearsThem() {
    val heard = mutableListOf<String>()
    val delegate =
        object : SyncTelemetry {
          override fun event(report: SyncReport) {
            heard += report.key.key
          }

          override fun breadcrumb(crumb: SyncBreadcrumb) {
            heard += crumb.message()
          }
        }
    val telemetry = LoggingSyncTelemetry(delegate, log, controls)

    telemetry.breadcrumb(SyncBreadcrumb.Cleanup(deleted = 3, pending = 1))
    telemetry.event(
        SyncReport(
            SyncEventKey.HASH_MISMATCH,
            step = SyncStep.COMPACT,
            counts = mapOf(SyncCountKey.FILES to 4),
        )
    )

    assertEquals(
        listOf(
            "sync:cleanup:deleted=3:pending=1",
            "sync:event:sync.compaction.hashMismatch step=compact count.files=4",
        ),
        log.lines,
    )
    assertEquals(
        listOf("sync:cleanup:deleted=3:pending=1", "sync.compaction.hashMismatch"),
        heard,
    )
  }

  @Test
  fun everyDelayableCheckpointHasAStableLabel() {
    assertEquals(
        listOf(
            "after_stage",
            "after_create",
            "after_acknowledge",
            "after_staged_delete",
            "after_cleanup_delete",
            "after_apply_fetch",
            "after_apply",
        ),
        CycleDelayableCheckpoints.map { it.label() },
    )
  }

  @Test
  fun everyMoveJoinAndConvergeStepCanBeDelayed() {
    assertEquals(
        (AssociationSteps.MOVE + AssociationSteps.JOIN + AssociationSteps.CONVERGE).map(
            SyncCheckpoint::AssociationStep
        ),
        AllCheckpoints.filterIsInstance<SyncCheckpoint.AssociationStep>(),
    )
    assertEquals(
        listOf("association_step_1", "association_step_27"),
        listOf(AssociationSteps.MOVE.first, AssociationSteps.CONVERGE.last).map {
          SyncCheckpoint.AssociationStep(it).label()
        },
    )
    assertTrue(AllCheckpoints.containsAll(CycleDelayableCheckpoints))
  }

  @Test
  fun everyErasureStepFromOneToNineCanBeDelayedUnderItsOwnKey() {
    assertEquals(
        ErasureSteps.All.map(ErasureSteps::checkpoint),
        AllCheckpoints.filterIsInstance<SyncCheckpoint.ErasureStep>(),
    )
    assertEquals(
        listOf("erasure_step_1", "erasure_step_9"),
        listOf(ErasureSteps.Persisted, ErasureSteps.SignedOut).map {
          ErasureSteps.checkpoint(it).label()
        },
    )
  }

  @Test
  fun aDelayArmedAtAnAssociationStepHoldsOnlyThatStep() = runTest {
    val pauses = mutableListOf<Duration>()
    val checkpoints = DebugSyncCheckpoints(controls, log) { pauses += it }
    controls.update { it.copy(delayAt = SyncCheckpoint.AssociationStep(5)) }

    checkpoints.reached(SyncCheckpoint.AssociationStep(4))
    checkpoints.reached(SyncCheckpoint.AssociationStep(5))

    assertEquals(listOf(SyncOverrides.DEFAULT_DELAY), pauses)
  }

  @Test
  fun aDelayArmedAfterTheApplyHoldsTheApplyCheckpoints() = runTest {
    val pauses = mutableListOf<Duration>()
    val checkpoints = DebugSyncCheckpoints(controls, log) { pauses += it }
    controls.update { it.copy(delayAt = SyncCheckpoint.AfterApplyFetch) }

    checkpoints.reached(SyncCheckpoint.AfterApply)
    checkpoints.reached(SyncCheckpoint.AfterApplyFetch)

    assertEquals(listOf(SyncOverrides.DEFAULT_DELAY), pauses)
    assertEquals(
        listOf(
            "sync:checkpoint:after_apply",
            "sync:checkpoint:after_apply_fetch",
            "sync:debug:delay.start:after_apply_fetch:20s",
            "sync:debug:delay.end:after_apply_fetch",
        ),
        log.lines,
    )
  }
}
