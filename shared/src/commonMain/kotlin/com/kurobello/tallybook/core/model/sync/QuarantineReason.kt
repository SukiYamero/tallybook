package com.kurobello.tallybook.core.model.sync

/** Why a listed file is not applied, never put in a manifest and never deleted. */
enum class QuarantineReason(val code: String) {
  DigestMismatch("digest_mismatch"),
  DecodeFailed("decode_failed"),
  UnreadableProperties("unreadable_properties"),

  /** A stamp beyond [StampBound.RECEIVE_TOLERANCE]; the listing step releases it once it is due. */
  FutureStamp("future_stamp"),

  /** A file stamped for another owner's account. */
  WrongOwner("wrong_owner"),

  /**
   * A file above the size the codec reads. It is never downloaded again and never deleted, so it is
   * not a cleanup reason; Back up now clears it and the next apply screens it once more.
   */
  TooLarge("too_large"),

  /**
   * A file the person chose to leave out: unlike every other reason it never blocks a compaction or
   * raises a choice.
   */
  Declined("declined"),
}
