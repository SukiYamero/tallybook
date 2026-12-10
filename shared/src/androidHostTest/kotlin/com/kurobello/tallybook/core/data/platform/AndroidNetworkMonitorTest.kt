package com.kurobello.tallybook.core.data.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidNetworkMonitorTest {
  @Test
  fun `emits false initially when there is no default network`() = runTest {
    val source = FakeNetworkEventSource(active = null)
    val values = mutableListOf<Boolean>()
    val job =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          AndroidNetworkMonitor(source).available.toList(values)
        }

    assertEquals(listOf(false), values)
    job.cancel()
  }

  @Test
  fun `emits the active network state first then distinct changes`() = runTest {
    val source = FakeNetworkEventSource(active = ActiveNetwork(1, validated = true))
    val values = mutableListOf<Boolean>()
    val job =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          AndroidNetworkMonitor(source).available.toList(values)
        }

    source.send(NetworkEvent.Available(1))
    source.send(NetworkEvent.CapabilitiesChanged(1, validated = true))
    source.send(NetworkEvent.Lost(1))
    source.send(NetworkEvent.Lost(1))
    source.send(NetworkEvent.Available(2))
    source.send(NetworkEvent.CapabilitiesChanged(2, validated = true))

    assertEquals(listOf(true, false, true), values)
    job.cancel()
  }

  @Test
  fun `the current state is the platform's, with no callback registered`() = runTest {
    val validated = FakeNetworkEventSource(active = ActiveNetwork(1, validated = true))
    val unvalidated = FakeNetworkEventSource(active = ActiveNetwork(1, validated = false))
    val none = FakeNetworkEventSource(active = null)

    assertEquals(true, AndroidNetworkMonitor(validated).currentlyAvailable())
    assertEquals(false, AndroidNetworkMonitor(unvalidated).currentlyAvailable())
    assertEquals(false, AndroidNetworkMonitor(none).currentlyAvailable())
    assertEquals(0, validated.registrations)
  }

  @Test
  fun `unregisters the callback when collection is cancelled`() = runTest {
    val source = FakeNetworkEventSource(active = null)
    val job =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          AndroidNetworkMonitor(source).available.toList(mutableListOf())
        }
    assertEquals(1, source.registrations)
    assertEquals(0, source.unregistrations)

    job.cancel()

    assertEquals(1, source.unregistrations)
  }

  @Test
  fun `each collection registers and unregisters its own callback`() = runTest {
    val source = FakeNetworkEventSource(active = null)
    val monitor = AndroidNetworkMonitor(source)

    repeat(2) {
      val job =
          launch(UnconfinedTestDispatcher(testScheduler)) {
            monitor.available.toList(mutableListOf())
          }
      job.cancel()
    }

    assertEquals(2, source.registrations)
    assertEquals(2, source.unregistrations)
  }
}

private class FakeNetworkEventSource(private val active: ActiveNetwork?) : NetworkEventSource {
  var registrations = 0
    private set

  var unregistrations = 0
    private set

  private var sink: ((NetworkEvent) -> Unit)? = null

  override fun register(sink: (NetworkEvent) -> Unit): () -> Unit {
    registrations += 1
    this.sink = sink
    return {
      unregistrations += 1
      this.sink = null
    }
  }

  override fun activeNetwork(): ActiveNetwork? = active

  fun send(event: NetworkEvent) {
    checkNotNull(sink) { "callback is not registered" }.invoke(event)
  }
}
