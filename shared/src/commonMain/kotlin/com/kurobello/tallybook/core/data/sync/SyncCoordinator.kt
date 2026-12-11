package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.dataset.GuestEraseCheck
import com.kurobello.tallybook.core.data.dataset.SessionLifecycleListener
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Decides when the open Google dataset runs a [SyncCycle] and exposes its [status]. It lives and
 * dies with its session: it starts on [onOpen], runs on the session's jobs and never starts a close
 * or a switch.
 *
 * Every trigger posts an event; one loop handles them in order, so cycles never overlap, and
 * whatever arrives during a cycle (or in the same instant) becomes exactly one more cycle of the
 * strongest mode asked. The rules are [SyncTriggers']: changes are debounced and held to one upload
 * per 5 minutes, foreground and connectivity run a cycle that publishes only if that allows,
 * ON_STOP flushes without compacting, a persisted pause blocks every automatic trigger, and
 * [backUpNow] and (for most pauses) foreground re-evaluate it. A device the platform reports
 * offline gets no automatic cycle; regaining connectivity runs one if there is a reason to.
 *
 * A local database failure inside a cycle is reported and becomes a retryable failure; it never
 * stops the loop.
 */
// One owner of the session's triggers and loop, and the two operations a whole-copy choice needs.
@Suppress("LongParameterList", "TooManyFunctions")
internal class SyncCoordinator(
    private val cycle: SyncCycle,
    private val stateStore: SyncStateStore,
    private val sources: SyncSources,
    private val session: SyncSession,
    private val clock: Clock,
    private val reporting: SyncReporting,
    private val guestErase: GuestEraseCheck = GuestEraseCheck.None,
) : SessionLifecycleListener, CycleControl {
  private val events = Channel<SyncEvent>(Channel.UNLIMITED)
  private val memory = SyncMemory(clock)
  private val triggers =
      SyncTriggers(stateStore, SyncTimers(session.jobs) { events.trySend(it) }, memory, clock)
  private val failureStreak = FailureStreak(stateStore, reporting.telemetry)
  private var started = false

  /**
   * The first cycle of a session that applies fetches the unreadable files again, so a file one app
   * version could not read is retried by the next one: an update always restarts the process.
   */
  private var retryOnOpen = true

  val status: StateFlow<SyncStatus>
    get() = memory.status

  override fun onOpen() {
    if (started) return
    started = true
    session.jobs.launch { loop() }
    session.jobs.launch {
      sources.changes.catch { reporting.failed(it) }.collect { events.trySend(SyncEvent.Changed) }
    }
    session.jobs.launch {
      sources.connectivity.distinctUntilChanged().collect {
        events.trySend(SyncEvent.Connectivity(it))
      }
    }
  }

  override fun onForeground() {
    events.trySend(SyncEvent.Foreground)
  }

  override fun onBackground() {
    events.trySend(SyncEvent.Background)
  }

  /** Clears any pause and runs a full cycle at once, whatever the throttle says. */
  suspend fun backUpNow(): SyncStatus = request(again = false)

  /** D3: forgets the verified base and the listing, then runs a full cycle that uploads a base. */
  suspend fun backUpAgain(): SyncStatus = request(again = true)

  override suspend fun <T> exclusive(block: suspend () -> T): T = cycle.exclusive(block)

  override fun requestCycle() {
    events.trySend(SyncEvent.Request(again = false, waiter = CompletableDeferred()))
  }

  private suspend fun request(again: Boolean): SyncStatus {
    val waiter = CompletableDeferred<SyncStatus>()
    return if (events.trySend(SyncEvent.Request(again, waiter)).isSuccess) {
      waiter.await()
    } else {
      status.value
    }
  }

  private suspend fun loop() {
    try {
      reporting.guarded {
        stateStore.snapshot()?.let { memory.show(it.initialStatus(clock.now())) }
      }
      for (first in events) {
        val batch = buildList {
          add(first)
          while (true) add(events.tryReceive().getOrNull() ?: break)
        }
        reporting.guarded { run(batch) }
      }
    } finally {
      events.close()
      while (true) {
        val abandoned = events.tryReceive().getOrNull() ?: break
        (abandoned as? SyncEvent.Request)?.waiter?.cancel()
      }
    }
  }

  private suspend fun run(batch: List<SyncEvent>) {
    val plan = Plan()
    try {
      batch.forEach { triggers.handle(it, plan) }
      plan.mode?.let { execute(it, plan) }
    } catch (error: CancellationException) {
      plan.waiters.forEach { it.cancel(error) }
      throw error
    } finally {
      plan.waiters.forEach { it.complete(status.value) }
    }
  }

  private suspend fun execute(mode: CycleMode, plan: Plan) {
    if (!session.pin()) return
    val markersOnly = mode == CycleMode.MarkersOnly
    val firstFetch = retryOnOpen && mode != CycleMode.PublishOnly && !markersOnly
    if (plan.retryUnreadable || firstFetch) {
      retryOnOpen = false
      stateStore.retryQuarantined()
    }
    when {
      plan.forgetBase -> stateStore.forgetVerifiedBase()
      plan.clearPause -> stateStore.clearPause()
    }
    if (!markersOnly) memory.show(SyncStatus.BackingUp)
    val result = runCycle(mode)
    if (markersOnly) {
      recordMarkersOnly(result)
    } else {
      memory.record(result)
      reporting.guarded { failureStreak.record(result) }
      // Only asks: the check runs on the app scope, so the coordinator never closes or switches.
      if (result.ranToEnd() || endedHeldAfterPublishing(result)) guestErase.cycleCompleted()
    }
  }

  /**
   * A held convergence keeps the dataset publishing, and [ListingInspector.heldStatus] turns only
   * an up-to-date result into these two: the upload was acknowledged and nothing is left in the
   * outbox. An update-required status with a persisted pause is the dataset's own stop, not a held
   * end.
   */
  private suspend fun endedHeldAfterPublishing(result: SyncStatus): Boolean =
      when (result) {
        SyncStatus.ConvergenceBlocked -> true
        SyncStatus.UpdateRequired -> stateStore.read()?.pause == null
        else -> false
      }

  // A pause held until requested only looks for a marker: any other outcome of that look must not
  // count as a failure of the dataset or replace the pause the person is shown.
  private suspend fun recordMarkersOnly(result: SyncStatus) {
    if (result == SyncStatus.ErasedElsewhere) {
      memory.record(result)
    } else {
      reporting.guarded { memory.recordListing(result, stateStore.read()?.pause?.toStatus()) }
    }
  }

  @Suppress("TooGenericExceptionCaught")
  private suspend fun runCycle(mode: CycleMode): SyncStatus =
      try {
        cycle.run(mode)
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        reporting.failed(error)
        SyncStatus.Failed("local_storage", retryable = true)
      }
}
