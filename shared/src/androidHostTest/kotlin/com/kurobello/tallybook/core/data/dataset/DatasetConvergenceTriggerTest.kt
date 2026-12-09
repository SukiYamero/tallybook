package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceTriggerTest {
  private class Harness(scope: TestScope, private val failing: Boolean = false) {
    val foreground = AppForeground()
    val calls = mutableListOf<DatasetId>()
    var release: CompletableDeferred<Unit?>? = null
    val trigger =
        DatasetConvergenceTrigger(
            converge = { winner ->
              calls += winner
              release?.also { release = null } ?: CompletableDeferred(Unit.takeUnless { failing })
            },
            foreground = foreground,
            scope = scope.backgroundScope,
        )
  }

  @Test
  fun `a request while the app is in the background waits for the foreground`() = runTest {
    val harness = Harness(this)

    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(emptyList(), harness.calls)

    harness.foreground.set(true)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls)
  }

  @Test
  fun `several requests coalesce to the lowest winner`() = runTest {
    val harness = Harness(this)

    listOf(HIGHER_ID, LOWER_ID, MIDDLE_ID).forEach(harness.trigger::requested)
    harness.foreground.set(true)
    runCurrent()

    assertEquals(listOf(LOWER_ID), harness.calls)
  }

  @Test
  fun `requests made while a convergence runs coalesce into the next one`() = runTest {
    val harness = Harness(this)
    harness.foreground.set(true)
    val running = CompletableDeferred<Unit?>()
    harness.release = running

    harness.trigger.requested(MIDDLE_ID)
    runCurrent()
    harness.trigger.requested(HIGHER_ID)
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(MIDDLE_ID), harness.calls)

    running.complete(Unit)
    runCurrent()
    assertEquals(listOf(MIDDLE_ID, LOWER_ID), harness.calls)
  }

  @Test
  fun `a failed convergence is not asked again until the next foreground`() = runTest {
    val harness = Harness(this, failing = true)
    harness.foreground.set(true)

    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls)

    // A cycle of the reopened dataset asks again, as it does on every run.
    repeat(3) { harness.trigger.requested(LOWER_ID) }
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls, "No retry loop while the app stays in front")

    harness.foreground.set(false)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls)

    harness.foreground.set(true)
    runCurrent()
    assertEquals(listOf(LOWER_ID, LOWER_ID), harness.calls)
  }

  @Test
  fun `a request after a successful convergence is served at once`() = runTest {
    val harness = Harness(this)
    harness.foreground.set(true)

    harness.trigger.requested(MIDDLE_ID)
    runCurrent()
    harness.trigger.requested(LOWER_ID)
    runCurrent()

    assertEquals(listOf(MIDDLE_ID, LOWER_ID), harness.calls)
  }
}
