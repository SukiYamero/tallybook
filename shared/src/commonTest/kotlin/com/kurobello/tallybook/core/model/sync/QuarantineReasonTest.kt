package com.kurobello.tallybook.core.model.sync

import kotlin.test.Test
import kotlin.test.assertEquals

class QuarantineReasonTest {

  @Test
  fun everyReasonHasAUniqueCodeThatResolvesBackToIt() {
    val codes = QuarantineReason.entries.map { it.code }

    assertEquals(codes.toSet().size, codes.size)
    QuarantineReason.entries.forEach { reason ->
      assertEquals(reason, QuarantineReason.entries.single { it.code == reason.code })
    }
  }

  @Test
  fun theStage3ReasonsKeepTheirStoredCodes() {
    assertEquals("future_stamp", QuarantineReason.FutureStamp.code)
    assertEquals("wrong_owner", QuarantineReason.WrongOwner.code)
    assertEquals("declined", QuarantineReason.Declined.code)
    assertEquals("too_large", QuarantineReason.TooLarge.code)
    assertEquals("too_large", SyncReasonCode.TOO_LARGE.code)
  }
}
