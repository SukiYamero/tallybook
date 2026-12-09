package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DriveProbeFindingsTest {
  @Test
  fun `clear token is confirmed when the token is cleared and a new one works`() {
    val result =
        clearTokenResult(
            GoogleAccessResult.Success(Unit),
            HttpStatusCode.Unauthorized,
            RenewedToken.Issued(changed = true, status = HttpStatusCode.OK),
        )

    assertEquals(DriveProbeVerdict.Confirmed, result.verdict)
  }

  @Test
  fun `clear token is not confirmed when re-authorizing returns the same token`() {
    val result =
        clearTokenResult(
            GoogleAccessResult.Success(Unit),
            HttpStatusCode.Unauthorized,
            RenewedToken.Issued(changed = false, status = HttpStatusCode.OK),
        )

    assertEquals(DriveProbeVerdict.NotConfirmed, result.verdict)
    assertTrue("tokenChanged=false" in result.observation)
  }

  @Test
  fun `clear token is not confirmed when the new token fails or the clear failed`() {
    val rejected =
        clearTokenResult(
            GoogleAccessResult.Success(Unit),
            HttpStatusCode.Unauthorized,
            RenewedToken.Issued(changed = true, status = HttpStatusCode.Unauthorized),
        )
    val notCleared =
        clearTokenResult(
            GoogleAccessResult.Failure(GoogleAccessError.Unavailable),
            HttpStatusCode.OK,
            RenewedToken.Issued(changed = true, status = HttpStatusCode.OK),
        )
    val failed =
        clearTokenResult(
            GoogleAccessResult.Success(Unit),
            HttpStatusCode.Unauthorized,
            RenewedToken.Failed(GoogleAccessError.Network),
        )

    assertEquals(DriveProbeVerdict.NotConfirmed, rejected.verdict)
    assertEquals(DriveProbeVerdict.NotConfirmed, notCleared.verdict)
    assertEquals(DriveProbeVerdict.NotConfirmed, failed.verdict)
  }
}
