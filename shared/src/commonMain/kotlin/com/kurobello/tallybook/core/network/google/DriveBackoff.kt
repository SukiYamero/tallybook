package com.kurobello.tallybook.core.network.google

import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

private val retryDelays = listOf(1.seconds, 2.seconds, 4.seconds)
private const val MAX_JITTER_MILLIS = 1_000L

/**
 * Runs [call] and retries it up to three more times, after 1 s, 2 s and 4 s plus up to 1 s of
 * jitter, only while it fails with [GoogleApiError.RateLimited] or [GoogleApiError.Transient]. Any
 * other outcome, including a network failure, is returned at once. [pause] suspends, so a cancelled
 * caller stops waiting; both [pause] and [random] are injectable so tests need no real time.
 */
internal suspend fun <T> withDriveBackoff(
    pause: suspend (Duration) -> Unit = { delay(it) },
    random: Random = Random.Default,
    call: suspend () -> GoogleApiResult<T>,
): GoogleApiResult<T> {
  var result = call()
  for (wait in retryDelays) {
    if (!result.isRetryable()) return result
    pause(wait + random.nextLong(MAX_JITTER_MILLIS + 1).milliseconds)
    result = call()
  }
  return result
}

private fun GoogleApiResult<*>.isRetryable(): Boolean =
    this is GoogleApiResult.Failure &&
        (error == GoogleApiError.RateLimited || error == GoogleApiError.Transient)
