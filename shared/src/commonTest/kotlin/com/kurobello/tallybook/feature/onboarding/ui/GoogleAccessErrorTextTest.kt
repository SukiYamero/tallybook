package com.kurobello.tallybook.feature.onboarding.ui

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import kotlin.test.Test
import kotlin.test.assertEquals

class GoogleAccessErrorTextTest {
  @Test
  fun everyErrorHasAMessage() {
    assertEquals(GoogleAccessError.entries.toSet(), googleAccessErrorStrings.keys)
  }
}
