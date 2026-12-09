package com.kurobello.tallybook.core.data.platform

import kotlinx.coroutines.flow.Flow

/**
 * Connectivity hint for retrying pending backups. `true` only means the platform considers the
 * default network usable; a Google response is the only proof that Drive is reachable.
 */
interface NetworkMonitor {
  /** Emits the current state on collection, then every change. Never completes. */
  val available: Flow<Boolean>
}
