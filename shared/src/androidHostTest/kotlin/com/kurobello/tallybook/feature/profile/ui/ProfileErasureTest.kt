package com.kurobello.tallybook.feature.profile.ui

import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingErase
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

  @Test
  fun `the unfinished status shows for the linked account or the blocked dataset`() {
    assertNull(pendingEraseAction(emptyList()))
    assertEquals(
        PendingEraseAction.Retry,
        pendingEraseAction(listOf(PendingErase(A_DATASET, true, true))),
    )
    assertEquals(
        PendingEraseAction.Retry,
        pendingEraseAction(listOf(PendingErase(A_DATASET, true, false))),
    )
    assertEquals(
        PendingEraseAction.SignIn,
        pendingEraseAction(listOf(PendingErase(A_DATASET, false, true))),
    )
  }

  @Test
  fun `an erasure of another account while a different one is linked is not a Profile row`() {
    assertNull(pendingEraseAction(listOf(PendingErase(A_DATASET, false, false))))
    assertEquals(
        PendingEraseAction.Retry,
        pendingEraseAction(
            listOf(PendingErase(A_DATASET, false, false), PendingErase(B_DATASET, true, true))
        ),
    )
  }
}
