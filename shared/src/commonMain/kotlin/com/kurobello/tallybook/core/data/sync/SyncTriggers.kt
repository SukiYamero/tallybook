package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.time.Clock
import kotlinx.coroutines.CompletableDeferred

/** The one cycle a batch of events turned into, however many of them asked for one. */
internal class Plan {
  var mode: CycleMode? = null
    private set

  var clearPause = false
  var forgetBase = false

  /** An explicit request fetches an unreadable file once more; foreground does not. */
  var retryUnreadable = false
  val waiters = mutableListOf<CompletableDeferred<SyncStatus>>()

  fun want(requested: CycleMode, clearsPause: Boolean = false) {
    mode = requested.orStronger(mode)
    clearPause = clearPause || clearsPause
  }
}

/**
 * Pauses whose re-evaluation is expensive and whose cause a new foreground does not change: a
 * could-not-verify cycle downloads the whole base and its changes again, and a too-large one
 * re-encodes the dataset (about 4 MB). Only an explicit request (Back up now, back up again) clears
 * them.
 */
private val HELD_UNTIL_REQUESTED = setOf(SyncPause.CouldNotVerify, SyncPause.TooLarge)

/**
 * The rules of the backup README, "Sync coordinator", as decisions: each event either adds to the
 * [Plan] of the batch, arms a timer, or does nothing. A persisted pause blocks every automatic
 * trigger; foreground, connectivity (for Drive full) and an explicit request clear it first, except
 * that the pauses in [HELD_UNTIL_REQUESTED] survive foreground, which only looks for an erase
 * marker at most once per [LISTING_FRESH]. Used from the coordinator's loop only.
 */
internal class SyncTriggers(
    private val stateStore: SyncStateStore,
    private val timers: SyncTimers,
    private val memory: SyncMemory,
    private val clock: Clock,
) {
  suspend fun handle(event: SyncEvent, plan: Plan) {
    when (event) {
      SyncEvent.Changed -> timers.restartDebounce()
      is SyncEvent.DebounceElapsed -> if (timers.debounceElapsed(event.generation)) onChanges(plan)
      SyncEvent.WindowEnd -> onDeadline(plan, CycleMode.Full)
      SyncEvent.FlushHold -> onDeadline(plan, CycleMode.PublishOnly)
      is SyncEvent.Connectivity -> onConnectivity(event.available, plan)
      SyncEvent.Foreground -> onForegrounded(plan)
      SyncEvent.Background -> onBackgrounded(plan)
      is SyncEvent.Request -> {
        plan.want(CycleMode.Full, clearsPause = true)
        plan.retryUnreadable = true
        plan.forgetBase = plan.forgetBase || event.again
        plan.waiters += event.waiter
      }
    }
  }

  /** The quiet time after a change elapsed: a dirty dataset publishes when the window allows. */
  private suspend fun onChanges(plan: Plan) {
    val snap = stateStore.snapshot() ?: return
    if (snap.paused || !snap.dirty) return
    memory.markPending(snap.state.pause)
    val remaining = windowRemaining(snap)
    if (remaining == null) automatic(snap, CycleMode.Full, plan) else timers.holdWindow(remaining)
  }

  /** The end of the upload window or of the 60-second hold: publish what is still dirty. */
  private suspend fun onDeadline(plan: Plan, mode: CycleMode) {
    val snap = stateStore.snapshot() ?: return
    if (snap.paused || !snap.dirty) return
    val remaining = windowRemaining(snap)
    if (mode == CycleMode.Full && remaining != null) {
      timers.holdWindow(remaining)
    } else {
      automatic(snap, mode, plan)
    }
  }

  private suspend fun onForegrounded(plan: Plan) {
    val snap = stateStore.snapshot() ?: return
    if (snap.state.pause in HELD_UNTIL_REQUESTED) {
      // The pause stays, but another device may have erased the account meanwhile.
      if (memory.listingIsStale()) automatic(snap, CycleMode.MarkersOnly, plan)
      return
    }
    afterWindow(snap, plan, clearsPause = snap.paused)
  }

  private suspend fun onConnectivity(available: Boolean, plan: Plan) {
    val regained = available && memory.online == false
    memory.online = available
    if (!regained) return
    val snap = stateStore.snapshot() ?: return
    val pause = snap.state.pause
    val worthIt =
        snap.dirty ||
            pause == SyncPause.DriveFull ||
            memory.endedUnreachable() ||
            memory.listingIsStale()
    if (worthIt && (pause == null || pause == SyncPause.DriveFull)) {
      afterWindow(snap, plan, clearsPause = pause != null)
    }
  }

  /** Full when the upload window is open, else a check that applies but never publishes. */
  private fun afterWindow(snap: SyncSnapshot, plan: Plan, clearsPause: Boolean) {
    val remaining = windowRemaining(snap)
    val mode = if (remaining == null) CycleMode.Full else CycleMode.CheckOnly
    if (remaining != null && snap.dirty) timers.holdWindow(remaining)
    automatic(snap, mode, plan, clearsPause)
  }

  private suspend fun onBackgrounded(plan: Plan) {
    val pending = timers.debouncePending
    timers.cancelDebounce()
    val snap = stateStore.snapshot() ?: return
    if (snap.paused || !(snap.dirty || pending)) return
    val state = snap.state
    val hold =
        if (state.hasBase && state.staged == null) {
          state.lastPublishAt?.remainingOf(FLUSH_HOLD, clock.now())
        } else {
          null
        }
    if (hold == null) automatic(snap, CycleMode.PublishOnly, plan) else timers.holdFlush(hold)
  }

  private fun windowRemaining(snap: SyncSnapshot) =
      snap.state.lastPublishAt?.remainingOf(CHANGE_WINDOW, clock.now())

  /**
   * Plans a cycle for a trigger no person asked for, unless the platform says the device is
   * offline: regaining connectivity runs it then, and an explicit request always runs.
   */
  private fun automatic(
      snap: SyncSnapshot,
      mode: CycleMode,
      plan: Plan,
      clearsPause: Boolean = false,
  ) {
    if (memory.online == false) {
      if (!snap.paused) memory.markOffline()
    } else {
      plan.want(mode, clearsPause)
    }
  }
}
