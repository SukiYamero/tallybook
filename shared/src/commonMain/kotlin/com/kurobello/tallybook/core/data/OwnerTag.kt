package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.data.sync.sha256Digest

/**
 * The first 16 hex characters of SHA-256 of the UTF-8 subject. Files on the phone carry it instead
 * of the subject, so they stay attributable to an account without their name identifying a person.
 */
internal object OwnerTag {
  const val LENGTH = 16

  fun of(subject: String): String =
      sha256Digest().also { it.update(subject.encodeToByteArray()) }.hex().take(LENGTH)
}
