package com.kurobello.tallybook.core.data.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeNetworkMonitor(initial: Boolean = true) : NetworkMonitor {
  val state = MutableStateFlow(initial)

  override val available: Flow<Boolean> = state
}
