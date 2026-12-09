package com.kurobello.tallybook.feature.profile.ui

import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfileErasureTest {
  @Test
  fun `the erase entry belongs to the linked Google card only`() {
    assertTrue(ProfileAccount.Google("a@example.com").offersGoogleErase())
    assertTrue(ProfileAccount.Google("a@example.com", isSigningOut = true).offersGoogleErase())
    assertFalse(ProfileAccount.Loading.offersGoogleErase())
    assertFalse(ProfileAccount.Guest(canLink = true).offersGoogleErase())
    assertFalse(ProfileAccount.Guest(canLink = false).offersGoogleErase())
  }
}
