package com.kurobello.tallybook.core.data.sync.simulation

/** Whose erase a device is working through: its own, or another device's it reacts to. */
internal enum class ErasureKind {
  Erase,
  Reaction,
}

/**
 * The stretch of Drive's audit log in which a device holds its account lock: from the gate of its
 * own erase, or from the persisted intent of a reaction, until the record that carries it is
 * cleared. Positions are audit lengths, so an event with [DriveEvent.seq] `n` is inside when
 * `startSeq <= n < clearedAt`. [markedAt] is the audit length when the local marker or the intent
 * was persisted; an erase that never got that far (a refusal) leaves no window. [startCall] is how
 * many calls the device's connection had made when the window opened.
 */
internal class ErasureWindow(
    val device: Int,
    val startSeq: Int,
    val kind: ErasureKind = ErasureKind.Erase,
    val startCall: Int = 0,
) {
  var markedAt: Int? = null
  var clearedAt: Int? = null

  val isOpen: Boolean
    get() = clearedAt == null

  fun covers(seq: Int): Boolean = seq >= startSeq && (clearedAt?.let { seq < it } ?: true)

  override fun toString(): String =
      "${kind.name.lowercase()} of d$device [$startSeq, marker=$markedAt, end=$clearedAt)"
}
