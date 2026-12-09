package com.kurobello.tallybook.core.data.dataset

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * The in-process half of an account's erase lock: it closes the window between the person's
 * confirmation and the moment the erase marker is persisted and the session closed, in which the
 * account's still-open coordinator could otherwise publish. Afterwards the persisted marker, and
 * the `Closing` state, are the lock, so a gate is held only for the erasure transition and never
 * for the process. It is per subject: another account's sessions are unaffected.
 */
class ErasureGate {
  private val held = MutableStateFlow<Set<String>>(emptySet())

  fun hold(subject: String) = held.update { it + subject }

  /** Idempotent. */
  fun release(subject: String) = held.update { it - subject }

  fun isHeld(subject: String): Boolean = subject in held.value
}
