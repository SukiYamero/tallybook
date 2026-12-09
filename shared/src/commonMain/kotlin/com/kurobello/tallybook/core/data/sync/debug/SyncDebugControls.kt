package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** The checkpoints of a sync cycle a delay can be armed at. */
internal val CycleDelayableCheckpoints: List<SyncCheckpoint> =
    listOf(
        SyncCheckpoint.AfterStage,
        SyncCheckpoint.AfterCreate,
        SyncCheckpoint.AfterAcknowledge,
        SyncCheckpoint.AfterStagedDelete,
        SyncCheckpoint.AfterCleanupDelete,
        SyncCheckpoint.AfterApplyFetch,
        SyncCheckpoint.AfterApply,
    )

private const val ASSOCIATION_STEPS = 30

/** The association's steps: the move uses 1-6, the join 11-17 and the convergence 21-27. */
internal val AssociationDelayableCheckpoints: List<SyncCheckpoint> =
    (1..ASSOCIATION_STEPS).map(SyncCheckpoint::AssociationStep)

/** The Google erasure's steps, in the order it reaches them. */
internal val ErasureDelayableCheckpoints: List<SyncCheckpoint> =
    ErasureSteps.All.map(ErasureSteps::checkpoint)

/** Every checkpoint a delay can be armed at. */
internal val DelayableCheckpoints: List<SyncCheckpoint> =
    CycleDelayableCheckpoints + AssociationDelayableCheckpoints + ErasureDelayableCheckpoints

/**
 * What a tester has changed in this process; nothing is persisted, so a kill or a restart restores
 * the production behavior.
 *
 * [changeThreshold] replaces the uncovered-change count that makes a compaction due, [compactNow]
 * makes it due at one change, [delayAt] holds the cycle for [delay] each time it reaches that
 * checkpoint (only inside a compaction when [delayOnlyInCompaction]), and [forceHashMismatch] makes
 * the compaction's canonical-hash check fail.
 */
internal data class SyncOverrides(
    val changeThreshold: Int? = null,
    val compactNow: Boolean = false,
    val delayAt: SyncCheckpoint? = null,
    val delay: Duration = DEFAULT_DELAY,
    val delayOnlyInCompaction: Boolean = false,
    val forceHashMismatch: Boolean = false,
) {
  companion object {
    val DEFAULT_DELAY = 20.seconds
  }
}

/** The debug build's in-memory [SyncOverrides], read by the seams the sync code exposes. */
internal class SyncDebugControls {
  val overrides: StateFlow<SyncOverrides>
    field = MutableStateFlow(SyncOverrides())

  /** Whether a compaction has started in the cycle that is running now. */
  @Volatile
  var compactionActive: Boolean = false
    private set

  fun update(transform: (SyncOverrides) -> SyncOverrides) = overrides.update(transform)

  fun reset() = overrides.update { SyncOverrides() }

  fun compactionStarted() {
    compactionActive = true
  }

  fun cycleEnded() {
    compactionActive = false
  }
}

internal class DebugCompactionTuning(private val controls: SyncDebugControls) : CompactionTuning {
  override val thresholds: CompactionThresholds
    get() {
      val current = controls.overrides.value
      val count =
          if (current.compactNow) 1
          else current.changeThreshold ?: CompactionThresholds.Default.changeCount
      return CompactionThresholds(changeCount = count)
    }

  override val forceHashMismatch: Boolean
    get() = controls.overrides.value.forceHashMismatch
}

/**
 * Logs each checkpoint a cycle reaches and holds it there when a delay is armed, so a tester can
 * kill the app in a known window. [pause] is injectable so tests need no real time.
 */
internal class DebugSyncCheckpoints(
    private val controls: SyncDebugControls,
    private val log: SyncDebugLog,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
) : SyncCheckpoints {
  override suspend fun reached(point: SyncCheckpoint) {
    val label = point.label()
    log.line("sync:checkpoint:$label")
    val armed = controls.overrides.value
    val holds =
        armed.delayAt == point && (!armed.delayOnlyInCompaction || controls.compactionActive)
    if (holds) {
      log.line("sync:debug:delay.start:$label:${armed.delay.inWholeSeconds}s")
      pause(armed.delay)
      log.line("sync:debug:delay.end:$label")
    }
  }
}

internal fun SyncCheckpoint.label(): String =
    when (this) {
      SyncCheckpoint.AfterStage -> "after_stage"
      SyncCheckpoint.AfterCreate -> "after_create"
      SyncCheckpoint.AfterAcknowledge -> "after_acknowledge"
      SyncCheckpoint.AfterStagedDelete -> "after_staged_delete"
      SyncCheckpoint.AfterCleanupDelete -> "after_cleanup_delete"
      SyncCheckpoint.AfterApplyFetch -> "after_apply_fetch"
      SyncCheckpoint.AfterApply -> "after_apply"
      is SyncCheckpoint.AssociationStep -> "association_step_$step"
      is SyncCheckpoint.ErasureStep -> "erasure_step_$step"
    }
