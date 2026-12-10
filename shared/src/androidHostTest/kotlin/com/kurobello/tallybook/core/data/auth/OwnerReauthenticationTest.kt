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
  fun `the owner's account is confirmed by one picker, one silent grant and one verification`() =
      runTest {
        val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
        val verifier = FakeVerifier()

        val result = OwnerReauthentication(client, verifier).confirm(owner)

        assertEquals(GoogleAccessResult.Success(ownerAccount), result)
        assertEquals(1, client.signIns)
        assertEquals(listOf(ownerAccount), client.silentRequests)
        assertEquals(emptyList(), client.authorized)
        assertEquals(listOf(ownerAccount), verifier.verified)
      }

  @Test
  fun `missing consent falls back to one interactive authorization`() = runTest {
    val client =
        FakeClient(
            signIn = GoogleAccessResult.Success(ownerAccount),
            silent = GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired),
        )
    val verifier = FakeVerifier()

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Success(ownerAccount), result)
    assertEquals(listOf(ownerAccount), client.silentRequests)
    assertEquals(listOf(ownerAccount), client.authorized)
    assertEquals(listOf(ownerAccount), verifier.verified)
  }

  @Test
  fun `an unauthorized verification is retried once with a fresh grant`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
    val verifier =
        FakeVerifier(
            GoogleAccessResult.Failure(GoogleAccessError.Unauthorized),
            GoogleAccessResult.Success(Unit),
        )

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Success(ownerAccount), result)
    assertEquals(listOf(TOKEN), client.invalidated.map { it.accessToken })
    assertEquals(listOf(ownerAccount, ownerAccount), client.silentRequests)
    assertEquals(listOf(ownerAccount, ownerAccount), verifier.verified)
  }

  @Test
  fun `a second unauthorized verification is returned after exactly one retry`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
    val verifier = FakeVerifier(GoogleAccessResult.Failure(GoogleAccessError.Unauthorized))

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Unauthorized), result)
    assertEquals(1, client.invalidated.size)
    assertEquals(2, verifier.verified.size)
  }

  @Test
  fun `other verification failures are not retried`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Success(ownerAccount))
    val verifier = FakeVerifier(GoogleAccessResult.Failure(GoogleAccessError.Network))

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Network), result)
    assertEquals(emptyList(), client.invalidated)
    assertEquals(1, verifier.verified.size)
  }

  @Test
  fun `other silent failures are returned without an interactive fallback`() = runTest {
    listOf(
            GoogleAccessError.Network,
            GoogleAccessError.Unauthorized,
            GoogleAccessError.Unavailable,
        )
        .forEach { error ->
          val client =
              FakeClient(
                  signIn = GoogleAccessResult.Success(ownerAccount),
                  silent = GoogleAccessResult.Failure(error),
              )
          val verifier = FakeVerifier()

          val result = OwnerReauthentication(client, verifier).confirm(owner)

          assertEquals(GoogleAccessResult.Failure(error), result)
          assertEquals(emptyList(), client.authorized)
          assertEquals(emptyList(), verifier.verified)
        }
  }

  @Test
  fun `another account is refused before any Drive token of either kind`() = runTest {
    val client = FakeClient(signIn = GoogleAccessResult.Success(otherAccount))
    val verifier = FakeVerifier()

    val result = OwnerReauthentication(client, verifier).confirm(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch), result)
    assertEquals(emptyList(), client.authorized)
    assertEquals(emptyList(), client.silentRequests)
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
            silent = GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired),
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
      private val silent: GoogleAccessResult<DriveAccessGrant> =
          GoogleAccessResult.Success(DriveAccessGrant(TOKEN, GoogleScopes.driveAccess)),
      private val authorization: GoogleAccessResult<DriveAccessGrant>? = null,
  ) : GoogleAccessClient {
    var signIns = 0
    val silentRequests = mutableListOf<GoogleAccount>()
    val invalidated = mutableListOf<DriveAccessGrant>()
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
      silentRequests += account
      return silent
    }

    override suspend fun invalidate(grant: DriveAccessGrant) {
      invalidated += grant
    }

    override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)
  }

  /** Answers with [results] in order, repeating the last one. */
  private class FakeVerifier(vararg results: GoogleAccessResult<Unit>) : DriveAccessVerifier {
    private val results = results.toList().ifEmpty { listOf(GoogleAccessResult.Success(Unit)) }

    val verified = mutableListOf<GoogleAccount>()

    override suspend fun verify(
        account: GoogleAccount,
        grant: DriveAccessGrant,
    ): GoogleAccessResult<Unit> {
      verified += account
      return results[minOf(verified.size, results.size) - 1]
    }
  }

  private companion object {
    const val TOKEN = "secret-token"
  }
}
