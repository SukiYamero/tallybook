package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.toOutcome
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Which parts of a cycle run: the ON_STOP flush never compacts, a throttled check never writes. */
enum class CycleMode {
  /**
   * Lists and looks for an erase marker naming the dataset, and does nothing else but the stray
   * sweep every listing makes: it settles, sets and clears no pause or state. Without a marker it
   * ends with the status of the pause it found.
   */
  MarkersOnly,

  /** List, apply other devices' files, publish and, when due, compact. */
  Full,

  /** The ON_STOP flush: list and publish only; it applies nothing. */
  PublishOnly,

  /**
   * Lists, analyzes and applies; it captures and uploads nothing. Like every mode that lists, it
   * still sweeps the strays of datasets an erase marker names.
   */
  CheckOnly,
}

/**
 * One publish cycle for one Google dataset, as a single suspend call: it never uploads to an
 * account, dataset or format it has not checked, acknowledges only bytes Drive was seen to hold,
 * and returns a truthful status. It composes tested parts and adds no rule of its own; the steps
 * are those of the backup README, "Sync cycle": [CycleChecks] (link, token, reconcile, list,
 * clock), [ListingInspector] (analysis and its pauses), [CycleApply] (other devices' files),
 * [CyclePublisher] (capture to acknowledgement) and [CycleMaintenance] (cleanup and compaction).
 *
 * Cycles are serialized. Pause gating is the caller's: the cycle runs when asked and persists the
 * pause its own checks decide. A storage failure of the local database throws; a Drive or token
 * failure is a status. Cancelling the call at any point leaves the staged file and the outbox for
 * the next cycle to settle, and nothing here touches financial rows.
 */
internal class SyncCycle(
    private val checks: CycleChecks,
    private val inspector: ListingInspector,
    private val apply: CycleApply,
    private val publisher: CyclePublisher,
    private val maintenance: CycleMaintenance,
    private val context: CycleContext,
) {
  private val lock = Mutex()

  suspend fun run(mode: CycleMode): SyncStatus = lock.withLock {
    context.startCycle()
    context.step = SyncStep.TOKEN
    context.telemetry.breadcrumb(SyncBreadcrumb.CycleStart)
    val status = execute(mode)
    context.telemetry.breadcrumb(SyncBreadcrumb.CycleEnd(context.step, status.toOutcome()))
    status
  }

  /** Runs [block] while no cycle runs and none starts: the same lock [run] holds. */
  suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }

  private suspend fun execute(mode: CycleMode): SyncStatus {
    if (mode == CycleMode.MarkersOnly) return checkMarkers()
    val outcome =
        checks
            .listing(mode)
            .andThen { inspector.inspect(it) }
            .andThen { if (mode == CycleMode.PublishOnly) Step.Ok(it) else apply.apply(it) }
            .andThen { inspector.remember(it) }
            .andThen { analysis -> finish(mode, analysis).map { analysis.decision } }
    return when (outcome) {
      is Step.Stop -> outcome.status
      is Step.Ok -> inspector.heldStatus(finalStatus(outcome.value))
    }
  }

  private suspend fun checkMarkers(): SyncStatus =
      when (val checked = checks.markers()) {
        is Step.Stop -> checked.status
        is Step.Ok -> context.stateStore.read()?.pause?.toStatus() ?: SyncStatus.Pending
      }

  /** A check publishes nothing; only a full cycle goes on to compaction. */
  private suspend fun finish(mode: CycleMode, analysis: Analysis): Step<Unit> =
      if (mode == CycleMode.CheckOnly) {
        Proceed
      } else {
        publisher.publish(analysis.decision, analysis.listing.serverTime).andThen { uploaded ->
          if (mode == CycleMode.Full) maintenance.maintain(analysis, uploaded) else Proceed
        }
      }

  /**
   * An edit made during the cycle, or no base of the dataset yet, is not backed up. A backed-up
   * dataset is up to date only while no file of another device is left unread: the analysis ran
   * after the apply, so it sees what the apply set aside.
   */
  private suspend fun finalStatus(decision: ListingDecision): SyncStatus {
    val (state, outbox) =
        context.stateStore.readTransaction { checkNotNull(current()) to outboxSize() }
    val unreadable = (decision as? ListingDecision.Ready)?.unreadableChanges?.size ?: 0
    return when {
      !state.hasBase || outbox > 0 -> SyncStatus.Pending
      unreadable > 0 -> SyncStatus.SomeFilesUnreadable(unreadable)
      else -> SyncStatus.UpToDate(state.lastPublishAt ?: context.clock.now())
    }
  }
}
