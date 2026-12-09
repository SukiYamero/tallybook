package com.kurobello.tallybook.core.data.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class NetworkStateTest {
  private val emitted = mutableListOf<Boolean>()
  private val tracker = NetworkStateTracker { emitted += it }

  @Test
  fun `no active network seeds false`() {
    tracker.seed(null)

    assertEquals(listOf(false), emitted)
  }

  @Test
  fun `validated active network seeds true`() {
    tracker.seed(ActiveNetwork(network = 1, validated = true))

    assertEquals(listOf(true), emitted)
  }

  @Test
  fun `unvalidated active network seeds false`() {
    tracker.seed(ActiveNetwork(network = 1, validated = false))

    assertEquals(listOf(false), emitted)
  }

  @Test
  fun `a new network is unavailable until its capabilities are validated`() {
    tracker.onEvent(NetworkEvent.Available(1))
    tracker.onEvent(NetworkEvent.CapabilitiesChanged(1, validated = true))
    tracker.onEvent(NetworkEvent.CapabilitiesChanged(1, validated = false))

    assertEquals(listOf(false, true, false), emitted)
  }

  @Test
  fun `losing the default network makes it unavailable`() {
    tracker.onEvent(NetworkEvent.CapabilitiesChanged(1, validated = true))
    tracker.onEvent(NetworkEvent.Lost(1))

    assertEquals(listOf(true, false), emitted)
  }

  @Test
  fun `losing the previous network after a switch keeps the new one available`() {
    tracker.onEvent(NetworkEvent.CapabilitiesChanged(1, validated = true))
    tracker.onEvent(NetworkEvent.Available(2))
    tracker.onEvent(NetworkEvent.CapabilitiesChanged(2, validated = true))
    tracker.onEvent(NetworkEvent.Lost(1))

    assertEquals(listOf(true, false, true, true), emitted)
  }

  @Test
  fun `available for the already known network keeps its validation`() {
    tracker.seed(ActiveNetwork(network = 1, validated = true))
    tracker.onEvent(NetworkEvent.Available(1))

    assertEquals(listOf(true, true), emitted)
  }

  @Test
  fun `seed after an event does not override the event state`() {
    tracker.onEvent(NetworkEvent.CapabilitiesChanged(1, validated = true))
    tracker.seed(null)

    assertEquals(listOf(true, true), emitted)
  }
}
