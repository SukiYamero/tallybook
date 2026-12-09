package com.kurobello.tallybook.core.network.google

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

internal class DriveBackoffTest {
  private val pauses = mutableListOf<Duration>()
  private var calls = 0

  private suspend fun <T> backoff(
      random: Random = Random(1),
      call: suspend () -> GoogleApiResult<T>,
  ) = withDriveBackoff(pause = { pauses += it }, random = random, call = call)

  private fun failing(error: GoogleApiError): suspend () -> GoogleApiResult<Unit> = {
    calls++
    GoogleApiResult.Failure(error)
  }

  @Test
  fun aSuccessIsReturnedWithoutWaiting() = runTest {
    val result = backoff {
      calls++
      GoogleApiResult.Success(Unit, null)
    }
    assertEquals(GoogleApiResult.Success(Unit, null), result)
    assertEquals(1, calls)
    assertEquals(emptyList(), pauses)
  }

  @Test
  fun rateLimitedAndTransientRetryAfterOneTwoAndFourSecondsPlusJitter() = runTest {
    listOf(GoogleApiError.RateLimited, GoogleApiError.Transient).forEach { error ->
      pauses.clear()
      calls = 0
      val result = backoff(call = failing(error))
      assertEquals(GoogleApiResult.Failure(error), result)
      assertEquals(4, calls)
      assertEquals(3, pauses.size)
      listOf(1.seconds, 2.seconds, 4.seconds).zip(pauses).forEach { (base, pause) ->
        assertEquals(true, pause >= base && pause <= base + 1.seconds, "$base -> $pause")
      }
    }
  }

  @Test
  fun jitterComesFromTheInjectedRandom() = runTest {
    val zero =
        object : Random() {
          override fun nextBits(bitCount: Int) = 0
        }
    backoff(random = zero, call = failing(GoogleApiError.Transient))
    assertEquals(listOf(1.seconds, 2.seconds, 4.seconds), pauses)
  }

  @Test
  fun otherFailuresAreNotRetried() = runTest {
    listOf(
            GoogleApiError.Unauthorized,
            GoogleApiError.PermissionDenied,
            GoogleApiError.StorageFull,
            GoogleApiError.NotFound,
            GoogleApiError.Conflict,
            GoogleApiError.Configuration,
            GoogleApiError.InvalidResponse,
            GoogleApiError.Network,
        )
        .forEach { error ->
          calls = 0
          assertEquals(GoogleApiResult.Failure(error), backoff(call = failing(error)))
          assertEquals(1, calls, error.name)
        }
    assertEquals(emptyList(), pauses)
  }

  @Test
  fun aRetrySucceedingStopsTheSchedule() = runTest {
    val result = backoff {
      calls++
      if (calls < 3) GoogleApiResult.Failure(GoogleApiError.Transient)
      else GoogleApiResult.Success("done", null)
    }
    assertEquals(GoogleApiResult.Success("done", null), result)
    assertEquals(3, calls)
    assertEquals(2, pauses.size)
  }

  @Test
  fun cancellationDuringTheWaitPropagates() = runTest {
    assertFailsWith<CancellationException> {
      withDriveBackoff(pause = { throw CancellationException("cancelled") }) {
        calls++
        GoogleApiResult.Failure(GoogleApiError.RateLimited)
      }
    }
    assertEquals(1, calls)
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun theDefaultPauseWaitsOnTheTestClock() = runTest {
    val started = testScheduler.currentTime
    val result =
        withDriveBackoff(random = Random(0)) {
          calls++
          if (calls == 1) GoogleApiResult.Failure(GoogleApiError.Transient)
          else GoogleApiResult.Success(Unit, null)
        }
    assertEquals(GoogleApiResult.Success(Unit, null), result)
    val waited = (testScheduler.currentTime - started).milliseconds
    assertEquals(true, waited >= 1.seconds && waited <= 2.seconds, "$waited")
  }
}
