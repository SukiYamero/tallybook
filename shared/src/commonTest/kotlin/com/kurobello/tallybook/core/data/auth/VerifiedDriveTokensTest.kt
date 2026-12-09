package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private const val SECRET = "secret-token"

@OptIn(ExperimentalCoroutinesApi::class)
internal class VerifiedDriveTokensTest {
  private val account = GoogleAccount("subject-A", "a@example.com", "A")
  private val owner = Dataset.Google(DatasetId.random(), "subject-A")
  private val client = FakeDriveClient()
  private val links = FakeAccountLinkRepository(AccountLink.Google(account))
  private val userInfoRequests = mutableListOf<String>()
  private var userInfoSubject = "subject-A"
  private var userInfoStatusFor: (String?) -> HttpStatusCode = { HttpStatusCode.OK }
  private val tokens =
      VerifiedDriveTokens(
          client,
          links,
          GoogleApiTransport(
              createGoogleHttpClient(
                  MockEngine { request ->
                    val bearer = request.headers[HttpHeaders.Authorization]
                    userInfoRequests += bearer.orEmpty()
                    respond(
                        """{"sub":"$userInfoSubject"}""",
                        userInfoStatusFor(bearer),
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                  }
              )
          ),
      )

  @Test
  fun consentRequiredPropagatesWithoutAnyUserInfoCall() = runTest {
    client.queue += GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

    val result = tokens.forOwner(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired), result)
    assertEquals(0, userInfoRequests.size)
  }

  @Test
  fun linkOfAnotherSubjectNeverReachesTheClient() = runTest {
    links.state.value = DataOutcome.Success(AccountLink.Google(account.copy(subject = "subject-B")))

    val result = tokens.forOwner(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch), result)
    assertEquals(0, client.tokenCalls)
  }

  @Test
  fun guestLinkIsAnIdentityMismatch() = runTest {
    links.state.value = DataOutcome.Success(AccountLink.Guest)

    assertEquals(
        GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch),
        tokens.forOwner(owner),
    )
    assertEquals(0, client.tokenCalls)
  }

  @Test
  fun tokenOfAnotherAccountIsRejectedAndNotCached() = runTest {
    userInfoSubject = "subject-B"
    client.queue += grant("first")
    client.queue += grant("second")

    val first = tokens.forOwner(owner)
    val second = tokens.forOwner(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch), first)
    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch), second)
    assertEquals(2, client.tokenCalls)
    assertEquals(2, userInfoRequests.size)
  }

  @Test
  fun verifiedGrantIsCachedPerIssuedToken() = runTest {
    client.queue += grant("first")

    val first = tokens.forOwner(owner)
    val second = tokens.forOwner(owner)

    assertEquals(first, second)
    assertEquals(1, client.tokenCalls)
    assertEquals(listOf("Bearer first"), userInfoRequests)
  }

  @Test
  fun invalidateForcesANewTokenAndANewCheck() = runTest {
    client.queue += grant("first")
    client.queue += grant("second")
    val first = assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(tokens.forOwner(owner))

    tokens.invalidate(first.value)
    val second = assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(tokens.forOwner(owner))

    assertEquals("second", second.value.accessToken)
    assertEquals(listOf("first"), client.invalidated)
    assertEquals(listOf("Bearer first", "Bearer second"), userInfoRequests)
  }

  @Test
  fun invalidatingAReplacedGrantKeepsTheNewOne() = runTest {
    client.queue += grant("first")
    client.queue += grant("second")
    val first = assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(tokens.forOwner(owner))
    tokens.invalidate(first.value)
    tokens.forOwner(owner)

    tokens.invalidate(first.value)
    tokens.forOwner(owner)

    assertEquals(listOf("first"), client.invalidated)
    assertEquals(2, client.tokenCalls)
  }

  @Test
  fun unauthorizedCallInvalidatesAndRetriesOnceWithAFreshToken() = runTest {
    client.queue += grant("first")
    client.queue += grant("second")
    val used = mutableListOf<String>()

    val outcome =
        tokens.withGrant(owner) { grant ->
          used += grant.accessToken
          if (grant.accessToken == "first") {
            GoogleApiResult.Failure(GoogleApiError.Unauthorized)
          } else {
            GoogleApiResult.Success("done", null)
          }
        }

    assertEquals(DriveCall.Completed(GoogleApiResult.Success("done", null)), outcome)
    assertEquals(listOf("first", "second"), used)
    assertEquals(listOf("first"), client.invalidated)
  }

  @Test
  fun secondUnauthorizedIsReturnedWithoutAThirdAttempt() = runTest {
    client.queue += grant("first")
    client.queue += grant("second")
    var calls = 0

    val outcome =
        tokens.withGrant(owner) {
          calls++
          GoogleApiResult.Failure(GoogleApiError.Unauthorized)
        }

    assertEquals(DriveCall.Completed(GoogleApiResult.Failure(GoogleApiError.Unauthorized)), outcome)
    assertEquals(2, calls)
    assertEquals(2, client.tokenCalls)
  }

  @Test
  fun failureOtherThanUnauthorizedIsNotRetried() = runTest {
    client.queue += grant("first")
    var calls = 0

    val outcome =
        tokens.withGrant(owner) {
          calls++
          GoogleApiResult.Failure(GoogleApiError.RateLimited)
        }

    assertEquals(DriveCall.Completed(GoogleApiResult.Failure(GoogleApiError.RateLimited)), outcome)
    assertEquals(1, calls)
    assertEquals(emptyList<String>(), client.invalidated)
  }

  @Test
  fun missingTokenSkipsTheCall() = runTest {
    client.queue += GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    var calls = 0

    val outcome =
        tokens.withGrant(owner) {
          calls++
          GoogleApiResult.Success(Unit, null)
        }

    assertEquals(DriveCall.NoToken(GoogleAccessError.ConsentRequired), outcome)
    assertEquals(0, calls)
  }

  @Test
  fun rejectedPlatformTokenIsReplacedOnceWhenUserInfoAnswers401() = runTest {
    client.queue += grant("stale")
    client.queue += grant("fresh")
    userInfoStatusFor = { bearer ->
      if (bearer == "Bearer stale") HttpStatusCode.Unauthorized else HttpStatusCode.OK
    }

    val result = assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(tokens.forOwner(owner))

    assertEquals("fresh", result.value.accessToken)
    assertEquals(listOf("stale"), client.invalidated)
  }

  @Test
  fun grantWithoutDriveScopeNeedsConsent() = runTest {
    client.queue += DriveAccessGrant("first", setOf(GoogleScopes.OPEN_ID)).asSuccess()

    val result = tokens.forOwner(owner)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired), result)
    assertEquals(0, userInfoRequests.size)
  }

  @Test
  fun concurrentCallersShareOneAuthorizationAndOneUserInfoCall() = runTest {
    val gate = CompletableDeferred<Unit>()
    client.gate = gate
    client.queue += grant("first")

    val callers = List(3) { async { tokens.forOwner(owner) } }
    runCurrent()
    assertEquals(1, client.tokenCalls)
    gate.complete(Unit)
    val results = callers.map { it.await() }

    assertEquals(1, results.toSet().size)
    assertEquals(1, client.tokenCalls)
    assertEquals(1, userInfoRequests.size)
  }

  @Test
  fun cancelledCallerLeavesNothingCachedAndTheNextCallerStillWorks() = runTest {
    client.gate = CompletableDeferred()
    val cancelled = launch { tokens.forOwner(owner) }
    runCurrent()
    cancelled.cancel()
    advanceUntilIdle()
    client.gate = null
    client.queue += grant("second")

    val result = assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(tokens.forOwner(owner))

    assertEquals("second", result.value.accessToken)
    assertEquals(listOf("Bearer second"), userInfoRequests)
  }

  @Test
  fun noResultOrGrantPrintsTheToken() = runTest {
    client.queue += grant(SECRET)
    val granted = tokens.forOwner(owner)
    userInfoSubject = "subject-B"
    tokens.invalidate((granted as GoogleAccessResult.Success).value)
    client.queue += grant(SECRET)
    val mismatch = tokens.forOwner(owner)
    client.queue += GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    val outcome = tokens.withGrant(owner) { GoogleApiResult.Failure(GoogleApiError.Unauthorized) }

    listOf(granted, mismatch, outcome).forEach { assertFalse(SECRET in it.toString()) }
  }

  private fun grant(token: String) = DriveAccessGrant(token, GoogleScopes.driveAccess).asSuccess()

  private fun DriveAccessGrant.asSuccess() = GoogleAccessResult.Success(this)

  private class FakeDriveClient : GoogleAccessClient {
    val queue = ArrayDeque<GoogleAccessResult<DriveAccessGrant>>()
    val invalidated = mutableListOf<String>()
    var gate: CompletableDeferred<Unit>? = null
    var tokenCalls = 0
      private set

    override val isAvailable: Boolean = true

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = error("not used")

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> = error("The sync path must never present UI")

    override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> {
      tokenCalls++
      gate?.await()
      return queue.removeFirst()
    }

    override suspend fun invalidate(grant: DriveAccessGrant) {
      invalidated += grant.accessToken
    }

    override suspend fun signOut(): GoogleAccessResult<Unit> = error("not used")
  }
}
