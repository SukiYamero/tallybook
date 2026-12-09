package com.kurobello.tallybook.core.data.dataset

/**
 * The persisted request to erase an account's local data because another device erased it. [device]
 * is the sanitized name of that device, `null` when it gave none.
 */
data class ErasedElsewhereIntent(val device: String?) {
  // A device name identifies a person's hardware and must not reach logs.
  override fun toString(): String = "ErasedElsewhereIntent"
}

/** What the person is told once, after the local erase finished. The account is never named. */
data class ErasedElsewhereNotice(val device: String?) {
  override fun toString(): String = "ErasedElsewhereNotice"
}

/** The answer of `markErasedElsewhere`. */
enum class ErasedElsewhereMark {
  /** The record carries the intent now (it may already have). */
  Marked,

  /** The request no longer applies to any record; nothing changed. */
  NotApplicable,
}
