package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.listedFile
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetConvergenceTriggerTest {
  private class Harness(scope: TestScope, private val result: Boolean? = true) {
    val newerApp = MutableStateFlow<DatasetId?>(null)
    val foreground = AppForeground()
    val calls = mutableListOf<DatasetId>()
    var release: CompletableDeferred<Boolean?>? = null
    val trigger =
        DatasetConvergenceTrigger(
            converge = { winner ->
              calls += winner
              release?.also { release = null } ?: CompletableDeferred(result)
            },
            foreground = foreground,
            scope = scope.backgroundScope,
            newerApp = { newerApp.value },
            onListing = { files -> if (files.isEmpty()) newerApp.value = null },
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
  fun `the trigger tells the cycle which winner needs a newer app`() = runTest {
    val harness = Harness(this).apply { newerApp.value = LOWER_ID }

    assertEquals(true, harness.trigger.needsNewerApp(LOWER_ID))
    assertEquals(false, harness.trigger.needsNewerApp(HIGHER_ID))
  }

  @Test
  fun `a winner known to need a newer app is not tried again on a foreground`() = runTest {
    val harness = Harness(this, result = false)
    harness.foreground.set(true)
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls)
    harness.newerApp.value = LOWER_ID

    repeat(3) {
      harness.foreground.set(false)
      runCurrent()
      harness.foreground.set(true)
      runCurrent()
      harness.trigger.requested(LOWER_ID)
      runCurrent()
    }

    assertEquals(listOf(LOWER_ID), harness.calls, "Nothing changes what the app can read")
  }

  @Test
  fun `a winner known to need a newer app is tried again when the person backs up now`() = runTest {
    val harness = Harness(this, result = false)
    harness.newerApp.value = LOWER_ID
    harness.foreground.set(true)
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(emptyList(), harness.calls)

    harness.trigger.retryNow()
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls)

    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls, "One explicit retry is one attempt")

    harness.trigger.retryNow()
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID, LOWER_ID), harness.calls)
  }

  @Test
  fun `another winner is never held back by the one that needs a newer app`() = runTest {
    val harness = Harness(this, result = false)
    harness.newerApp.value = MIDDLE_ID
    harness.foreground.set(true)

    harness.trigger.requested(LOWER_ID)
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
    val running = CompletableDeferred<Boolean?>()
    harness.release = running

    harness.trigger.requested(MIDDLE_ID)
    runCurrent()
    harness.trigger.requested(HIGHER_ID)
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(MIDDLE_ID), harness.calls)

    running.complete(true)
    runCurrent()
    assertEquals(listOf(MIDDLE_ID, LOWER_ID), harness.calls)
  }

  @Test
  fun `a failed convergence is not asked again until the next foreground`() = runTest {
    val harness = Harness(this, result = null)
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

  @Test
  fun `a held convergence is not asked again until the next foreground`() = runTest {
    val harness = Harness(this, result = false)
    harness.foreground.set(true)

    harness.trigger.requested(LOWER_ID)
    runCurrent()
    repeat(3) { harness.trigger.requested(LOWER_ID) }
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls, "Cycles of the reopened dataset do not retry")

    harness.foreground.set(false)
    runCurrent()
    harness.foreground.set(true)
    runCurrent()
    assertEquals(listOf(LOWER_ID, LOWER_ID), harness.calls)
  }

  @Test
  fun `back up now retries a convergence that did not complete on the next request`() = runTest {
    val harness = Harness(this, result = false)
    harness.foreground.set(true)
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls)

    harness.trigger.retryNow()
    runCurrent()

    assertEquals(listOf(LOWER_ID, LOWER_ID), harness.calls, "The request that was waiting runs")
  }

  @Test
  fun `a retry asked while nothing is waiting does not start a convergence by itself`() = runTest {
    val harness = Harness(this, result = false)
    harness.foreground.set(true)

    harness.trigger.retryNow()
    runCurrent()

    assertEquals(emptyList(), harness.calls)
  }

  @Test
  fun `a listing that ends the hold lets the next request converge again`() = runTest {
    val harness = Harness(this, result = false)
    harness.foreground.set(true)
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    harness.newerApp.value = LOWER_ID
    harness.trigger.requested(LOWER_ID)
    runCurrent()
    assertEquals(listOf(LOWER_ID), harness.calls, "The hold skips it")

    harness.trigger.listed(emptyList())
    harness.trigger.requested(LOWER_ID)
    runCurrent()

    assertEquals(listOf(LOWER_ID, LOWER_ID), harness.calls)
    assertEquals(false, harness.trigger.needsNewerApp(LOWER_ID))
  }

  @Test
  fun `a listing that leaves the hold standing changes nothing`() = runTest {
    val harness = Harness(this, result = false)
    harness.foreground.set(true)
    harness.newerApp.value = LOWER_ID

    harness.trigger.listed(listOf(listedFile("lower-base", dataset = LOWER_ID.value)))
    harness.trigger.requested(LOWER_ID)
    runCurrent()

    assertEquals(emptyList(), harness.calls)
    assertEquals(true, harness.trigger.needsNewerApp(LOWER_ID))
  }
}
