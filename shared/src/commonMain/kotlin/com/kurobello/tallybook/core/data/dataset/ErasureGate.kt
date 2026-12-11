package com.kurobello.tallybook.core.data.dataset

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * One party's claim on a subject's [ErasureGate]. Only the party that was given it can lift it, so
 * a party that failed or was refused never lifts a claim that another party still depends on.
 */
class ErasureHold internal constructor(internal val subject: String)

/**
 * The in-process half of an account's erase lock: it closes the window between the person's
 * confirmation and the moment the erase marker is persisted and the session closed, in which the
 * account's still-open coordinator could otherwise publish. Afterwards the persisted marker, and
 * the `Closing` state, are the lock, so a gate is held only for the erasure transition and never
 * for the process. It is per subject: another account's sessions are unaffected.
 *
 * Holds are owned: a subject stays held while any [ErasureHold] on it is live. The one exception is
 * [release] by subject, for the code that clears the subject's record, after which nothing is left
 * to lock.
 */
class ErasureGate {
  private val held = MutableStateFlow<Map<String, Set<ErasureHold>>>(emptyMap())

  /** Adds a hold that coexists with the holds already on [subject]. */
  fun hold(subject: String): ErasureHold {
    val hold = ErasureHold(subject)
    held.update { it + (subject to it[subject].orEmpty() + hold) }
    return hold
  }

  /**
   * Holds [subject] unless anything holds it, and returns the hold, or `null` when it was already
   * held: the check and the hold are one step.
   */
  fun tryHold(subject: String): ErasureHold? {
    val hold = ErasureHold(subject)
    while (true) {
      val current = held.value
      if (!current[subject].isNullOrEmpty()) return null
      if (held.compareAndSet(current, current + (subject to setOf(hold)))) return hold
    }
  }

  /** Lifts [hold] and nothing else; idempotent. */
  fun release(hold: ErasureHold) = held.update { current ->
    val rest = current[hold.subject].orEmpty() - hold
    if (rest.isEmpty()) current - hold.subject else current + (hold.subject to rest)
  }

  /**
   * Lifts every hold on [subject], for the clear of its record: a gate held for a record that is
   * gone would refuse the account's next dataset. Idempotent.
   */
  fun release(subject: String) = held.update { it - subject }

  fun isHeld(subject: String): Boolean = !held.value[subject].isNullOrEmpty()
}
