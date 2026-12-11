package com.kurobello.tallybook.core.data.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** iOS stays guest-only, so there is no Google dataset whose backups connectivity could retry. */
class IosNetworkMonitor : NetworkMonitor {
  override val available: Flow<Boolean> = MutableStateFlow(true)
}
