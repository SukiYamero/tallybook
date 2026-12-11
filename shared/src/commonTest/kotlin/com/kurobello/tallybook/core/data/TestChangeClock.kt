package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.map
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.updateAndFetch
import kotlin.time.Instant

// Atomics instead of locks: this fixture lives in commonTest, which also compiles for iOS.
/**
 * Deterministic [ChangeClock] that is prepared on construction and issues one stamp per millisecond
 * from [startEpochMillis], so tests can predict and count every stamp a write issues.
 */
@OptIn(ExperimentalAtomicApi::class)
class TestChangeClock(
    private val startEpochMillis: Long = DEFAULT_START_EPOCH_MILLIS,
    private val node: String = DEFAULT_NODE,
) : ChangeClock {
  private class State(val issued: List<ChangeStamp>, val nextMillis: Long)

  private val state = AtomicReference(State(emptyList(), startEpochMillis))
  private val prepares = AtomicInt(0)
  private val resetCalls = AtomicReference(emptyList<Pair<Instant, ChangeStamp?>>())

  val issuedStamps: List<ChangeStamp>
    get() = state.load().issued

  /** Every `(now, floor)` a [resetTo] call received, in order. */
  val resets: List<Pair<Instant, ChangeStamp?>>
    get() = resetCalls.load()

  val prepareCalls: Int
    get() = prepares.load()

  override suspend fun prepare(
      storedMax: suspend () -> DataOutcome<ChangeStamp?>
  ): DataOutcome<Unit> {
    val outcome = storedMax()
    prepares.incrementAndFetch()
    return outcome.map {}
  }

  override fun next(): ChangeStamp {
    val updated = state.updateAndFetch { previous ->
      State(
          previous.issued +
              ChangeStamp.of(epochMillis = previous.nextMillis, counter = 0, node = node),
          previous.nextMillis + 1,
      )
    }
    return updated.issued.last()
  }

  override suspend fun resetTo(now: Instant, floor: ChangeStamp?) {
    resetCalls.updateAndFetch { it + (now to floor) }
    val floorNext = floor?.let { it.epochMillis + 1 }
    state.updateAndFetch { State(it.issued, maxOf(now.toEpochMilliseconds(), floorNext ?: 0L)) }
  }

  override fun observe(stamp: ChangeStamp, bound: Instant): Boolean =
      stamp.epochMillis <= bound.toEpochMilliseconds()

  companion object {
    const val DEFAULT_START_EPOCH_MILLIS: Long = 1_700_000_000_000
    const val DEFAULT_NODE: String = "00000000000000aa"
  }
}
