package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.dataset.OrphanKeepReason
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReport
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Applies the consent switch and once-per-session dedupe before anything reaches the platform
 * [ErrorReportSink]. Reporting must never change what the person sees, so nothing here throws.
 *
 * Until the stored choice is read, events are held in a small bounded queue so an early failure
 * cannot slip past a switch the person already turned off.
 */
@OptIn(ExperimentalAtomicApi::class)
@Suppress("TooManyFunctions") // One entry point per signal it fans out, each a short delegate.
class ErrorReporting(
    private val sink: ErrorReportSink,
    preferences: AppPreferencesRepository,
    scope: CoroutineScope,
) : DataFailureReporter, SyncTelemetry, OrphanReporter {

  private sealed interface Event {
    data class Breadcrumb(val message: String) : Event

    data class Capture(val failure: ReportedFailure) : Event

    data class SyncEvent(val key: String, val tags: Map<String, String>) : Event
  }

  private sealed interface State {
    data class Pending(val events: List<Event>) : State

    data class Resolved(val enabled: Boolean) : State
  }

  private val state = AtomicReference<State>(State.Pending(emptyList()))
  private val seen = AtomicReference<Set<Pair<DataOperation, KClass<out Throwable>>>>(emptySet())
  private val seenSync = AtomicReference<Set<Pair<SyncEventKey, SyncReasonCode?>>>(emptySet())

  init {
    scope.launch {
      preferences.preferences
          .map { it.errorReportsEnabled() }
          .catch { emit(false) }
          .distinctUntilChanged()
          .collect(::resolve)
    }
  }

  override fun onWrite(operation: DataOperation) = dispatch(Event.Breadcrumb(operation.key))

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    capture(operation, cause)
  }

  override fun report(reason: OrphanKeepReason, cause: Throwable): Boolean =
      capture(DataOperation.DATASET_RECOVER_ORPHAN, cause)

  private fun capture(operation: DataOperation, cause: Throwable): Boolean {
    val fresh =
        state.load() != State.Resolved(enabled = false) &&
            seen.firstOccurrence(operation to cause::class)
    if (fresh) dispatch(Event.Capture(ReportedFailure(operation, cause)))
    return fresh
  }

  /** Sent once per process for each `(key, reason)`: the first already signals the bug. */
  override fun event(report: SyncReport) {
    if (state.load() == State.Resolved(enabled = false)) return
    if (seenSync.firstOccurrence(report.key to report.reason)) {
      dispatch(Event.SyncEvent(report.key.key, report.tags()))
    }
  }

  override fun breadcrumb(crumb: SyncBreadcrumb) = dispatch(Event.Breadcrumb(crumb.message()))

  fun navigated(destination: String) = dispatch(Event.Breadcrumb("screen:$destination"))

  val canSendProblemReport: Boolean
    get() = sink.canSendFeedback

  /** Feedback is an explicit act, so it is sent even when automatic reports are off. */
  @Suppress("TooGenericExceptionCaught") // A failing sink must not surface as an app failure.
  suspend fun sendProblemReport(report: ProblemReport): Boolean =
      try {
        sink.sendFeedback(report, includeContext = state.load() == State.Resolved(enabled = true))
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (_: Throwable) {
        false
      }

  /**
   * "On" is published only once the sink is up, so events dispatched while it starts stay held
   * instead of reaching an SDK that would drop them after their dedupe key is spent. "Off" is
   * published first so nothing new reaches a sink that is tearing down.
   */
  private suspend fun resolve(enabled: Boolean) {
    if (!enabled) {
      state.store(State.Resolved(enabled = false))
      applyToSink(enabled = false)
      return
    }
    applyToSink(enabled = true)
    val previous = state.exchange(State.Resolved(enabled = true))
    if (previous is State.Pending) previous.events.forEach(::deliver)
  }

  @Suppress("TooGenericExceptionCaught") // A failing sink must not surface as an app failure.
  private suspend fun applyToSink(enabled: Boolean) {
    try {
      sink.setEnabled(enabled)
    } catch (cancellation: CancellationException) {
      throw cancellation
    } catch (_: Throwable) {}
  }

  private fun dispatch(event: Event) {
    while (true) {
      when (val current = state.load()) {
        is State.Resolved -> {
          if (current.enabled) deliver(event)
          return
        }
        is State.Pending -> {
          val held = State.Pending((current.events + event).takeLast(MAX_HELD_EVENTS))
          if (state.compareAndSet(current, held)) return
        }
      }
    }
  }

  private fun deliver(event: Event) = guarded {
    when (event) {
      is Event.Breadcrumb -> sink.breadcrumb(event.message)
      is Event.Capture -> sink.capture(event.failure)
      is Event.SyncEvent -> sink.captureEvent(event.key, event.tags)
    }
  }

  private companion object {
    const val MAX_HELD_EVENTS = 50
  }
}

@OptIn(ExperimentalAtomicApi::class)
private fun <T> AtomicReference<Set<T>>.firstOccurrence(key: T): Boolean {
  while (true) {
    val current = load()
    if (key in current) return false
    if (compareAndSet(current, current + key)) return true
  }
}

@Suppress("TooGenericExceptionCaught") // A failing sink must not surface as an app failure.
private inline fun guarded(block: () -> Unit) {
  try {
    block()
  } catch (_: Throwable) {}
}

/** A failed read counts as off: the choice is unknown, so nothing may leave the device. */
private fun DataOutcome<AppPreferencesState>.errorReportsEnabled(): Boolean =
    when (this) {
      is DataOutcome.Failure -> false
      is DataOutcome.Success ->
          when (val state = data) {
            is AppPreferencesState.Ready -> state.value.errorReportsEnabled
          }
    }
