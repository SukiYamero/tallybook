package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the coordinator reacts to; every source posts here and one loop handles them in order. */
internal sealed interface SyncEvent {
  /** A write to a stamped table. */
  data object Changed : SyncEvent

  /** [generation] tells a debounce that was restarted or cancelled since from the live one. */
  data class DebounceElapsed(val generation: Int) : SyncEvent

  data object WindowEnd : SyncEvent

  data object FlushHold : SyncEvent

  data class Connectivity(val available: Boolean) : SyncEvent

  data object Foreground : SyncEvent

  data object Background : SyncEvent

  /** Back up now ([again] false) or D3's back up again ([again] true). */
  class Request(val again: Boolean, val waiter: CompletableDeferred<SyncStatus>) : SyncEvent
}

/**
 * The three delayed triggers of a coordinator, each posting its event when it elapses: the quiet
 * time after a change, the end of the 5-minute upload window, and the end of the 60-second hold of
 * the ON_STOP flush. Used from the coordinator's loop only.
 */
internal class SyncTimers(
    private val jobs: CoroutineScope,
    private val post: (SyncEvent) -> Unit,
) {
  private var debounce: Job? = null
  private var generation = 0
  private var window: Job? = null
  private var flushHold: Job? = null

  val debouncePending: Boolean
    get() = debounce != null

  fun restartDebounce() {
    debounce?.cancel()
    val current = ++generation
    debounce = after(CHANGE_DEBOUNCE) { SyncEvent.DebounceElapsed(current) }
  }

  /** True when [generation] is the live debounce, which ends it. */
  fun debounceElapsed(generation: Int): Boolean {
    if (generation != this.generation || debounce == null) return false
    debounce = null
    return true
  }

  fun cancelDebounce() {
    debounce?.cancel()
    debounce = null
    generation++
  }

  /** Arms the end of the upload window unless one is already waiting. */
  fun holdWindow(remaining: Duration) {
    if (window?.isActive != true) window = after(remaining) { SyncEvent.WindowEnd }
  }

  /** Arms the 60-second mark unless one is already waiting: repeated ON_STOPs share it. */
  fun holdFlush(remaining: Duration) {
    if (flushHold?.isActive != true) flushHold = after(remaining) { SyncEvent.FlushHold }
  }

  private fun after(wait: Duration, event: () -> SyncEvent): Job = jobs.launch {
    delay(wait)
    post(event())
  }
}
