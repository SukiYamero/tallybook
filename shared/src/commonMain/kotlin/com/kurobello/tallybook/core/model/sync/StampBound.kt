package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * How far ahead of Google's time a received stamp may be. An honest stamp is at most the sender's
 * server time plus the publish tolerance, and the receiver's server time is later, so a stamp above
 * [limit] is never honest. Applying one would also keep this device from publishing until Google's
 * time catches up with it, so the margin stays small.
 */
object StampBound {
  val RECEIVE_TOLERANCE: Duration = 15.minutes

  /** The latest stamp millis a received file may carry at [serverTime]. */
  fun limit(serverTime: Instant): Instant =
      Instant.fromEpochMilliseconds(
          (serverTime.toEpochMilliseconds() + RECEIVE_TOLERANCE.inWholeMilliseconds).coerceIn(
              0L,
              ChangeStamp.MAX_EPOCH_MILLIS,
          )
      )

  /** The highest root stamp; `SEED` rows never travel, so they do not count. */
  fun maxStamp(aggregates: Collection<SyncAggregate>): ChangeStamp? =
      aggregates.map { it.stamp }.filter { it != ChangeStamp.SEED }.maxOrNull()

  fun exceeds(aggregates: Collection<SyncAggregate>, serverTime: Instant): Boolean {
    val max = maxStamp(aggregates) ?: return false
    return max.epochMillis > limit(serverTime).toEpochMilliseconds()
  }
}
