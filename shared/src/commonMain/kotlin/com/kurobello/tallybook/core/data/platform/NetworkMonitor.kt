package com.kurobello.tallybook.core.data.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Connectivity hint for retrying pending backups. `true` only means the platform considers the
 * default network usable; a Google response is the only proof that Drive is reachable.
 */
interface NetworkMonitor {
  /** Emits the current state on collection, then every change. Never completes. */
  val available: Flow<Boolean>

  /**
   * What the platform reports now. A fresh collection of [available] may open with a transient
   * `false` before the network's capabilities arrive, so a decision that reads the state once (the
   * message of a refusal) asks this instead of taking the first emission.
   */
  suspend fun currentlyAvailable(): Boolean = available.first()
}
