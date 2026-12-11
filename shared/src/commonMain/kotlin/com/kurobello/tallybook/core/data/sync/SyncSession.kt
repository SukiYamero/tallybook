package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * The dataset session a coordinator and its cycles belong to: [jobs] is the session's job scope,
 * cancelled when the session closes. [openEpoch] is the epoch of the session's scope while it is
 * the open one, `null` otherwise; a cycle pins it when it starts, and a later epoch (a whole-copy
 * replacement bumped the key) or a closing session makes the pin stale. While [gate] holds
 * [subject], the account of this session is being erased: no cycle starts and a running one stops
 * before it creates a file.
 */
internal class SyncSession(
    val jobs: CoroutineScope,
    private val subject: String,
    private val gate: ErasureGate,
    private val openEpoch: () -> Long?,
) {
  @Volatile private var pinned: Long? = null

  /** Pins the open session's epoch for the cycle about to run; false when it is not open. */
  fun pin(): Boolean {
    pinned = if (gate.isHeld(subject)) null else openEpoch()
    return pinned != null
  }

  /** Whether the session that pinned the running cycle is still the open one, unchanged. */
  fun isCurrent(): Boolean = !gate.isHeld(subject) && pinned?.let { it == openEpoch() } ?: false
}

/** What wakes a coordinator besides the app's lifecycle. */
internal class SyncSources(val connectivity: Flow<Boolean>, val changes: Flow<Unit>)

/** Where a coordinator reports what a person cannot act on. */
internal class SyncReporting(val telemetry: SyncTelemetry, val failures: DataFailureReporter) {
  fun failed(error: Throwable) = failures.onFailure(DataOperation.SYNC_CYCLE, error)

  /** One failed read or write must not end the loop that every later trigger depends on. */
  @Suppress("TooGenericExceptionCaught")
  suspend fun guarded(block: suspend () -> Unit) {
    try {
      block()
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failed(error)
    }
  }
}

/**
 * Counts consecutive cycles that ended with the same non-retryable failure, and raises
 * `REPEATED_FAILURE` when the streak reaches three. Any other outcome ends the streak.
 */
internal class FailureStreak(
    private val stateStore: SyncStateStore,
    private val telemetry: SyncTelemetry,
) {
  suspend fun record(result: SyncStatus) {
    if (result is SyncStatus.Failed && !result.retryable) {
      val streak = stateStore.recordFailure(result.reason)
      if (streak == REPEATED_FAILURE_STREAK) {
        telemetry.event(
            SyncReport(
                SyncEventKey.REPEATED_FAILURE,
                reason = reasonOf(result.reason),
                counts = mapOf(SyncCountKey.FAILURE_STREAK to streak),
            )
        )
      }
    } else if (stateStore.read()?.failure != null) {
      stateStore.clearFailure()
    }
  }

  private fun reasonOf(reason: String): SyncReasonCode {
    val code = reason.substringBefore(':')
    return SyncReasonCode.entries.firstOrNull { it.code == code } ?: SyncReasonCode.UNKNOWN
  }
}
