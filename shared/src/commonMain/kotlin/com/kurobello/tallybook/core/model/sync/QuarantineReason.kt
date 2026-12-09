package com.kurobello.tallybook.core.model.sync

/** Why a listed file is not applied, never put in a manifest and never deleted. */
enum class QuarantineReason(val code: String) {
  DigestMismatch("digest_mismatch"),
  DecodeFailed("decode_failed"),
  UnreadableProperties("unreadable_properties"),
}
