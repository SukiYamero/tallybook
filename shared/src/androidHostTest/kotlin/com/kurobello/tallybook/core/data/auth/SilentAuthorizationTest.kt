package com.kurobello.tallybook.core.data.auth

import com.google.android.gms.common.api.CommonStatusCodes
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SilentAuthorizationTest {
  @Test
  fun `a pending resolution means consent is required even when a token is present`() {
    val outcome = silentGrantOutcome(true, "token", GoogleScopes.driveAccess)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired), outcome)
  }

  @Test
  fun `a grant missing a Drive scope means consent is required`() {
    val outcome = silentGrantOutcome(false, "token", setOf(GoogleScopes.OPEN_ID))

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired), outcome)
  }

  @Test
  fun `a granted result without a token is unauthorized`() {
    assertEquals(
        GoogleAccessResult.Failure(GoogleAccessError.Unauthorized),
        silentGrantOutcome(false, null, GoogleScopes.driveAccess),
    )
    assertEquals(
        GoogleAccessResult.Failure(GoogleAccessError.Unauthorized),
        silentGrantOutcome(false, " ", GoogleScopes.driveAccess),
    )
  }

  @Test
  fun `a granted result carries its token and scopes`() {
    val success =
        assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(
            silentGrantOutcome(false, "token", GoogleScopes.driveAccess)
        )

    assertEquals("token", success.value.accessToken)
    assertEquals(GoogleScopes.driveAccess, success.value.grantedScopes)
  }

  @Test
  fun `sign in required from Play services means consent is required`() {
    assertEquals(
        GoogleAccessError.ConsentRequired,
        silentApiError(CommonStatusCodes.SIGN_IN_REQUIRED),
    )
    assertEquals(GoogleAccessError.Network, silentApiError(CommonStatusCodes.NETWORK_ERROR))
  }
}
