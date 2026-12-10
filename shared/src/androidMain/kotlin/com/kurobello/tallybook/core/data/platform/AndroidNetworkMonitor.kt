package com.kurobello.tallybook.core.data.platform

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Seam over `ConnectivityManager` so registration and cleanup are testable without Android. */
internal interface NetworkEventSource {
  /** Starts delivering events to [sink] and returns the function that stops them. */
  fun register(sink: (NetworkEvent) -> Unit): () -> Unit

  fun activeNetwork(): ActiveNetwork?
}

class AndroidNetworkMonitor internal constructor(private val source: NetworkEventSource) :
    NetworkMonitor {
  constructor(
      connectivityManager: ConnectivityManager
  ) : this(ConnectivityNetworkEventSource(connectivityManager))

  override val available: Flow<Boolean> =
      callbackFlow {
            val tracker = NetworkStateTracker { trySend(it) }
            val unregister = source.register(tracker::onEvent)
            tracker.seed(source.activeNetwork())
            awaitClose(unregister)
          }
          .distinctUntilChanged()

  override suspend fun currentlyAvailable(): Boolean = source.activeNetwork()?.validated == true
}

private class ConnectivityNetworkEventSource(private val connectivityManager: ConnectivityManager) :
    NetworkEventSource {
  override fun register(sink: (NetworkEvent) -> Unit): () -> Unit {
    val callback =
        object : ConnectivityManager.NetworkCallback() {
          override fun onAvailable(network: Network) {
            sink(NetworkEvent.Available(network.networkHandle))
          }

          override fun onCapabilitiesChanged(
              network: Network,
              networkCapabilities: NetworkCapabilities,
          ) {
            sink(
                NetworkEvent.CapabilitiesChanged(
                    network.networkHandle,
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                )
            )
          }

          override fun onLost(network: Network) {
            sink(NetworkEvent.Lost(network.networkHandle))
          }
        }
    connectivityManager.registerDefaultNetworkCallback(callback)
    return { connectivityManager.unregisterNetworkCallback(callback) }
  }

  override fun activeNetwork(): ActiveNetwork? {
    val network = connectivityManager.activeNetwork ?: return null
    val validated =
        connectivityManager
            .getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    return ActiveNetwork(network.networkHandle, validated)
  }
}
