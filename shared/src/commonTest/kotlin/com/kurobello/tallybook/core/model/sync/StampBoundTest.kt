package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

class StampBoundTest {

  private val serverTime = Instant.fromEpochMilliseconds(1_800_000_000_000)
  private val limitMillis = serverTime.toEpochMilliseconds() + 15.minutes.inWholeMilliseconds

  private fun stamp(millis: Long, counter: Int = 0, node: String = REMOTE_NODE) =
      ChangeStamp.of(millis, counter, node)

  private fun movimiento(id: String, stamp: ChangeStamp, children: List<SyncChild> = emptyList()) =
      SyncAggregate.of(
          MovimientoRow(
              id = id,
              tipo = "GASTO",
              montoMinor = 1_000,
              fecha = "2026-01-15",
              descripcion = null,
              createdAt = "2026-01-15T10:00:00Z",
              titulo = null,
              categoriaId = "cat",
              cuentaId = "cue",
              medioPago = "EFECTIVO",
              recurrenciaId = null,
              updatedAt = stamp.value,
              deletedAt = null,
          ),
          children,
      )

  @Test
  fun theReceiveToleranceIsFifteenMinutes() {
    assertEquals(15.minutes, StampBound.RECEIVE_TOLERANCE)
  }

  @Test
  fun theLimitIsTheServerTimePlusTheToleranceCappedAtTheFormatMaximum() {
    assertEquals(limitMillis, StampBound.limit(serverTime).toEpochMilliseconds())
    assertEquals(
        ChangeStamp.MAX_EPOCH_MILLIS,
        StampBound.limit(
                Instant.fromEpochMilliseconds(
                    ChangeStamp.MAX_EPOCH_MILLIS - 1.minutes.inWholeMilliseconds
                )
            )
            .toEpochMilliseconds(),
    )
    assertEquals(
        ChangeStamp.MAX_EPOCH_MILLIS,
        StampBound.limit(Instant.fromEpochMilliseconds(ChangeStamp.MAX_EPOCH_MILLIS))
            .toEpochMilliseconds(),
    )
  }

  @Test
  fun aStampExceedsTheBoundOnlyAboveTheLimit() {
    data class Case(val name: String, val millis: Long, val expected: Boolean)
    val cases =
        listOf(
            Case("far in the past", 1, false),
            Case("at the server time", serverTime.toEpochMilliseconds(), false),
            Case("one millisecond below the limit", limitMillis - 1, false),
            Case("exactly at the limit", limitMillis, false),
            Case("one millisecond above the limit", limitMillis + 1, true),
            Case("the format maximum", ChangeStamp.MAX_EPOCH_MILLIS, true),
        )

    cases.forEach { case ->
      val aggregates =
          listOf(movimiento("m", stamp(case.millis, counter = ChangeStamp.MAX_COUNTER)))
      assertEquals(case.expected, StampBound.exceeds(aggregates, serverTime), case.name)
    }
  }

  @Test
  fun theFormatMaximumIsWithinTheBoundWhenTheLimitIsCappedToIt() {
    val nearMax =
        Instant.fromEpochMilliseconds(ChangeStamp.MAX_EPOCH_MILLIS - 1.minutes.inWholeMilliseconds)

    assertFalse(
        StampBound.exceeds(listOf(movimiento("m", stamp(ChangeStamp.MAX_EPOCH_MILLIS))), nearMax)
    )
  }

  @Test
  fun maxStampIsTheHighestRootAndOneAheadRowDecidesTheFile() {
    val aggregates =
        listOf(
            movimiento("a", stamp(1_000)),
            movimiento("b", stamp(limitMillis + 5)),
            movimiento("c", stamp(2_000)),
        )

    assertEquals(stamp(limitMillis + 5), StampBound.maxStamp(aggregates))
    assertTrue(StampBound.exceeds(aggregates, serverTime))
  }

  @Test
  fun seedRowsAndEmptyInputNeverExceed() {
    val seed = listOf(movimiento("seed", ChangeStamp.SEED))

    assertNull(StampBound.maxStamp(seed))
    assertNull(StampBound.maxStamp(emptyList()))
    assertFalse(StampBound.exceeds(seed, serverTime))
    assertFalse(StampBound.exceeds(emptyList(), serverTime))
    assertEquals(
        stamp(2_000),
        StampBound.maxStamp(
            listOf(movimiento("seed", ChangeStamp.SEED), movimiento("a", stamp(2_000)))
        ),
    )
  }

  @Test
  fun childrenCarryNoStampOfTheirOwn() {
    val withChild =
        movimiento(
            "m",
            stamp(1_000),
            listOf(MovimientoEtiquetaRow(parentId = "m", etiquetaId = "tag", posicion = 0)),
        )

    assertEquals(stamp(1_000), StampBound.maxStamp(listOf(withChild)))
    assertFalse(StampBound.exceeds(listOf(withChild), serverTime))
  }

  @Test
  fun observingTheLimitLeavesTheClockAboveTheObservedStamp() = runTest {
    val clock = preparedClock(wallMillis = 1_000)
    val observed = stamp(limitMillis, counter = 7)

    assertTrue(clock.observe(observed, StampBound.limit(serverTime)))

    assertTrue(clock.next() > observed)
  }

  @Test
  fun aRefusedStampLeavesTheClockWhereItWas() = runTest {
    val clock = preparedClock(wallMillis = 1_000)

    assertFalse(clock.observe(stamp(limitMillis + 1), StampBound.limit(serverTime)))

    assertEquals(ChangeStamp.of(1_000, 0, LOCAL_NODE), clock.next())
  }

  @Test
  fun aCounterAtItsMaximumCarriesIntoTheMillis() = runTest {
    val clock = preparedClock(wallMillis = 1_000)

    assertTrue(
        clock.observe(
            stamp(limitMillis, counter = ChangeStamp.MAX_COUNTER),
            StampBound.limit(serverTime),
        )
    )

    assertEquals(ChangeStamp.of(limitMillis + 1, 0, LOCAL_NODE), clock.next())
  }

  private suspend fun preparedClock(wallMillis: Long): HybridChangeClock =
      HybridChangeClock(
              object : Clock {
                override fun now(): Instant = Instant.fromEpochMilliseconds(wallMillis)
              },
              object : InstallationIdRepository {
                override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(LOCAL_NODE)
              },
          )
          .also { it.prepare { DataOutcome.Success(null) } }

  private companion object {
    const val LOCAL_NODE = "0123456789abcdef"
    const val REMOTE_NODE = "fedcba9876543210"
  }
}
