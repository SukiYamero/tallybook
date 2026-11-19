package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReport
import kotlin.concurrent.Volatile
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
 */
@OptIn(ExperimentalAtomicApi::class)
class ErrorReporting(
    private val sink: ErrorReportSink,
    preferences: AppPreferencesRepository,
    scope: CoroutineScope,
) : DataFailureReporter {

  @Volatile private var enabled = true
  private val seen = AtomicReference<Set<Pair<DataOperation, KClass<out Throwable>>>>(emptySet())

  init {
    scope.launch {
      preferences.preferences
          .map { it.errorReportsEnabled() }
          .distinctUntilChanged()
          .catch {}
          .collect { isEnabled ->
            enabled = isEnabled
            guarded { sink.setEnabled(isEnabled) }
          }
    }
  }

  override fun onWrite(operation: DataOperation) = guarded { sink.breadcrumb(operation.key) }

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    if (enabled && firstOccurrence(operation to cause::class)) {
      guarded { sink.capture(ReportedFailure(operation, cause)) }
    }
  }

  fun navigated(destination: String) = guarded { sink.breadcrumb("screen:$destination") }

  /** Feedback is an explicit act, so it is sent even when automatic reports are off. */
  @Suppress("TooGenericExceptionCaught") // A failing sink must not surface as an app failure.
  suspend fun sendProblemReport(report: ProblemReport): Boolean =
      try {
        sink.sendFeedback(report, includeContext = enabled)
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (_: Throwable) {
        false
      }

  private fun firstOccurrence(key: Pair<DataOperation, KClass<out Throwable>>): Boolean {
    while (true) {
      val current = seen.load()
      if (key in current) return false
      if (seen.compareAndSet(current, current + key)) return true
    }
  }

  @Suppress("TooGenericExceptionCaught") // A failing sink must not surface as an app failure.
  private inline fun guarded(block: () -> Unit) {
    try {
      block()
    } catch (_: Throwable) {}
  }
}

private fun DataOutcome<AppPreferencesState>.errorReportsEnabled(): Boolean =
    when (this) {
      is DataOutcome.Failure -> true
      is DataOutcome.Success ->
          when (val state = data) {
            is AppPreferencesState.Ready -> state.value.errorReportsEnabled
            AppPreferencesState.Uninitialized -> true
          }
    }
