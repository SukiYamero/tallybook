package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.time.Instant

/** The single process-wide issuer of [ChangeStamp]s. */
interface ChangeClock {
  /**
   * Reads the node once and advances to [storedMax]; idempotent, never moves backward. Called at
   * startup before the first mutation and again after any dataset replacement (future Drive
   * restore). Fails without preparing when the node or the stored maximum cannot be read.
   */
  suspend fun prepare(storedMax: suspend () -> DataOutcome<ChangeStamp?>): DataOutcome<Unit>

  /**
   * Synchronous so repositories can call it inside a SQLDelight transaction. Calling it before a
   * successful [prepare] is a programming error.
   */
  fun next(): ChangeStamp

  /**
   * Sets the last issued value to [now] (millis, counter 0), or to [floor] when that is higher. The
   * only way the clock moves backward, for repairing stamps issued while the device clock was
   * wrong. Invariant: afterwards no stamp at or below [floor] is issued, so the caller passes the
   * highest stamp still stored (every row it keeps) and the clock can never reissue one of them;
   * only stamps whose rows are being rewritten may fall above the reset point. Atomic against
   * concurrent [next] calls.
   */
  suspend fun resetTo(now: Instant, floor: ChangeStamp? = null)

  /**
   * Advances like [prepare] to a [stamp] seen on a received row, but never past [bound]: a stamp
   * whose millis exceed it leaves the clock untouched. Returns whether the stamp was within the
   * bound. Works before [prepare], since it needs no node.
   */
  fun observe(stamp: ChangeStamp, bound: Instant): Boolean
}
