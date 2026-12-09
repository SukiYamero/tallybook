package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest

class OwnerReauthenticationTest {
  private val owner = Dataset.Google(DatasetId.parse("dataset-owner")!!, "subject-A")
  private val ownerAccount = GoogleAccount("subject-A", "a@example.com", null)
  private val otherAccount = GoogleAccount("subject-B", "b@example.com", null)

  @Test
  fun `the owner's account is confirmed after one picker, one authorization and one verification`() =
      runTest {
        val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
        val verifier = FakeVerifier()

        val result = OwnerReauthentication(client, verifier).confirm(owner)

        assertEquals(GoogleAccessResult.Success(ownerAccount), result)
        assertEquals(1, client.signIns)
        assertEquals(listOf(ownerAccount), client.authorized)
        assertEquals(listOf(ownerAccount), verifier.verified)
        assertEquals(0, client.silentTokens)
      }

  @Test
  fun `another account is refused before any Drive authorization`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Success(otherAccount))
    val verifier = FakeVerifier()

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch), result)
    assertEquals(emptyList(), client.authorized)
    assertEquals(emptyList(), verifier.verified)
  }

  @Test
  fun `a cancelled picker stops without authorizing`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Failure(GoogleAccessError.Cancelled))
    val verifier = FakeVerifier()

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Cancelled), result)
    assertEquals(emptyList(), client.authorized)
    assertEquals(emptyList(), verifier.verified)
  }

  @Test
  fun `denied consent is reported and nothing is verified`() = runTest {
    val client =
        FakeClient(
            signIn = GoogleAccessResult.Success(ownerAccount),
            authorization = GoogleAccessResult.Failure(GoogleAccessError.PermissionDenied),
        )
    val verifier = FakeVerifier()

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.PermissionDenied), result)
    assertEquals(emptyList(), verifier.verified)
  }

  @Test
  fun `verifier failures and a pending cleanup pass through unchanged`() = runTest {
    listOf(GoogleAccessError.Network, GoogleAccessError.CleanupPending).forEach { error ->
      val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
      val verifier = FakeVerifier(GoogleAccessResult.Failure(error))

      val result = OwnerReauthentication(client, verifier).confirm(owner)

      assertEquals(GoogleAccessResult.Failure(error), result)
    }
  }

  @Test
  fun `the grant token never reaches the result or its text`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
    val verifier = FakeVerifier()

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertFalse(result.toString().contains(TOKEN))
    assertFalse(client.grant.toString().contains(TOKEN))
  }

  private class FakeClient(
      private val signIn: GoogleAccessResult<GoogleAccount>,
      private val authorization: GoogleAccessResult<DriveAccessGrant>? = null,
  ) : GoogleAccessClient {
    var signIns = 0
    var silentTokens = 0
    val authorized = mutableListOf<GoogleAccount>()
    val grant = DriveAccessGrant(TOKEN, GoogleScopes.driveAccess)

    override val isAvailable: Boolean = true

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> {
      signIns++
      return signIn
    }

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> {
      authorized += account
      return authorization ?: GoogleAccessResult.Success(grant)
    }

    override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> {
      silentTokens++
      return GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    }

    override suspend fun invalidate(grant: DriveAccessGrant) = Unit

    override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)
  }

  private class FakeVerifier(
      private val result: GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)
  ) : DriveAccessVerifier {
    val verified = mutableListOf<GoogleAccount>()

    override suspend fun verify(
        account: GoogleAccount,
        grant: DriveAccessGrant,
    ): GoogleAccessResult<Unit> {
      verified += account
      return result
    }
  }

  private companion object {
    const val TOKEN = "secret-token"
  }
}
