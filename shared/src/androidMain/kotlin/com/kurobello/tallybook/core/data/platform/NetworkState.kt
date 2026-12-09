package com.kurobello.tallybook.core.data.platform

internal sealed interface NetworkEvent {
  val network: Long

  data class Available(override val network: Long) : NetworkEvent

  data class CapabilitiesChanged(override val network: Long, val validated: Boolean) : NetworkEvent

  data class Lost(override val network: Long) : NetworkEvent
}

internal data class ActiveNetwork(val network: Long, val validated: Boolean)

/** The default network and whether the platform validated it (reached the internet). */
internal data class NetworkState(val network: Long? = null, val validated: Boolean = false) {
  // Switching networks delivers `Available(new)` before `Lost(old)`, so a loss only counts when it
  // is the current default network's.
  fun reduce(event: NetworkEvent): NetworkState =
      when (event) {
        is NetworkEvent.Available ->
            if (event.network == network) this else NetworkState(event.network, validated = false)
        is NetworkEvent.CapabilitiesChanged -> NetworkState(event.network, event.validated)
        is NetworkEvent.Lost -> if (event.network == network) NetworkState() else this
      }
}

/**
 * Folds callback events into the emitted state. The seed from the active network only applies
 * before any event: with no default network the callback never fires, so the seed (or its absence)
 * is the initial value. [emit] runs under the lock so seed and callback threads cannot reorder.
 */
internal class NetworkStateTracker(private val emit: (Boolean) -> Unit) {
  private var state = NetworkState()
  private var sawEvent = false

  @Synchronized
  fun onEvent(event: NetworkEvent) {
    sawEvent = true
    state = state.reduce(event)
    emit(state.validated)
  }

  @Synchronized
  fun seed(active: ActiveNetwork?) {
    if (!sawEvent && active != null) {
      state = NetworkState(active.network, active.validated)
    }
    emit(state.validated)
  }
}
