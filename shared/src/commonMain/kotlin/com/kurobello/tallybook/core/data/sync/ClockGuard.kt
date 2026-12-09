package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** How the device clock compares with Google's, from the `Date` header of a response. */
enum class ClockCheck {
  Ok,

  /** The clocks differ by more than the tolerance: nothing may be published. */
  DeviceClockOff,

  /** No server time came back, so nothing was compared. Proceed and record it. */
  Unknown,
}

/**
 * Keeps a wrong device clock out of Drive for one dataset: [check] decides whether publishing may
 * go on, and [repairFutureStamps] restamps rows written while the clock was ahead, once it is
 * right. [changeClock] is the process-wide clock; [localStore] is this dataset's.
 */
class ClockGuard(
    private val clock: Clock,
    private val changeClock: ChangeClock,
    private val localStore: SyncLocalStore,
) {

  /**
   * [ClockCheck.DeviceClockOff] when the device clock is more than [TOLERANCE_MINUTES] away from
   * [serverTime] in either direction; [ClockCheck.Unknown] when [serverTime] is `null`, which
   * leaves the decision to the caller (a missing header is no evidence the clock is off).
   */
  fun check(serverTime: Instant?): ClockCheck {
    if (serverTime == null) return ClockCheck.Unknown
    val skew = (clock.now() - serverTime).absoluteValue
    return if (skew > TOLERANCE) ClockCheck.DeviceClockOff else ClockCheck.Ok
  }

  /**
   * Restamps this device's unpublished rows stamped more than [TOLERANCE_MINUTES] after
   * [serverTime] and returns how many; `0` without touching the clock when there are none. Call it
   * only after [check] answered [ClockCheck.Ok], with the clock prepared.
   *
   * The clock is reset to [serverTime] plus the tolerance, and never below the highest stamp of a
   * row that stays. A device publishes only while its clock is within the tolerance of Google's, so
   * every stamp it ever published is at most that far ahead of Google's time then, hence of
   * [serverTime] now: the reset puts every later stamp above all of them without remembering them,
   * which a reset to [serverTime] alone would not (a newer edit would lose to a published version
   * stamped a few minutes ahead). The restamped rows and the stamps after them therefore sit at the
   * limit, which the repair does not flag again (it looks for millis strictly above it). When a
   * received row is itself above the limit the repair does nothing and returns 0, because the
   * restamped rows would land above it and be rewritten on every run; the publisher holds them back
   * until Google's time passes that row. The rows get fresh stamps in one transaction. The reset is
   * a suspend call, so it runs just before that transaction rather than inside it; a failure in
   * between leaves the rows unrepaired for the next run, never half-restamped.
   *
   * Rows in the outbox are restamped whatever node stamped them (a merged-in guest row with an old
   * node included). A future stamp on a row this node stamped whose stamp is staged for upload, or,
   * once the dataset has a base, that is not in the outbox, means the publishing gate failed once:
   * the call fails with a [FutureStampViolation] (inside `DataError.Local`) and rewrites nothing. A
   * future stamp of another installation outside the outbox came from Drive and is left alone. A
   * concurrent write that issued its stamp before the reset and commits after the transaction keeps
   * its stamp until the next run; the publisher holds such a row back (see
   * [CyclePublisher.publish]).
   */
  suspend fun repairFutureStamps(serverTime: Instant): DataOutcome<Int> {
    val limitMillis = limitMillis(serverTime)
    return localStore.restampFutureStamps(changeClock, limitMillis) { floor ->
      changeClock.resetTo(Instant.fromEpochMilliseconds(limitMillis), floor)
    }
  }

  companion object {
    const val TOLERANCE_MINUTES = 10
    private val TOLERANCE = TOLERANCE_MINUTES.minutes

    /** The latest stamp millis a row may carry and be published at [serverTime]. */
    internal fun limitMillis(serverTime: Instant): Long =
        (serverTime.toEpochMilliseconds() + TOLERANCE.inWholeMilliseconds).coerceIn(
            0L,
            ChangeStamp.MAX_EPOCH_MILLIS,
        )
  }
}
