package com.kurobello.tallybook.core.data.auth

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.auth.api.identity.zba
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.ApiKey
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.kurobello.tallybook.core.data.platform.FakeNetworkMonitor
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowLog

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AndroidGoogleAccessClientTest {
  private val account = GoogleAccount(SUBJECT, EMAIL, DISPLAY_NAME)

  @Test
  fun `a failure without a host logs the operation and a none state`() = runTest {
    ShadowLog.clear()
    val client = client(FakeAuthorization())

    val result = client.authorizeDrive(account)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Unavailable), result)
    assertEquals(
        listOf("op=authorizeDrive error=Unavailable state=none finishing=false destroyed=false"),
        authLog(),
    )
  }

  @Test
  fun `a Play services failure logs its numeric status and the host state`() = runTest {
    ShadowLog.clear()
    val authorization =
        FakeAuthorization(Tasks.forException(ApiException(Status(CommonStatusCodes.NETWORK_ERROR))))
    val client = client(authorization)
    val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    client.attach(activity) {}

    val result = settled { client.authorizeDrive(account) }

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Network), result)
    assertEquals(
        listOf(
            "op=authorizeDrive error=Network state=RESUMED finishing=false destroyed=false status=7"
        ),
        authLog(),
    )
  }

  @Test
  fun `the log line carries no account data`() = runTest {
    ShadowLog.clear()
    val client = client(FakeAuthorization())

    client.authorizeDrive(account)

    val log = authLog().joinToString("\n")
    listOf(SUBJECT, EMAIL, DISPLAY_NAME, "example.com").forEach { assertFalse(log.contains(it)) }
  }

  @Test
  fun `a failure with a resumed host logs the operation error and state without account data`() =
      runTest {
        ShadowLog.clear()
        val client = client(FakeAuthorization(tokenless()))
        client.attach(Robolectric.buildActivity(ComponentActivity::class.java).setup().get()) {}

        val result = settled { client.authorizeDrive(account) }

        assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Unauthorized), result)
        assertLogCarries("op=authorizeDrive", "error=Unauthorized", "state=RESUMED")
        assertNoAccountData()
      }

  @Test
  fun `a failure with a started host logs the operation error and state without account data`() =
      runWaitTest { authorization, client, controller ->
        ShadowLog.clear()
        controller.pause()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        advanceTimeBy(RESUME_BOUND_MS + 1)
        settle()

        assertEquals(
            GoogleAccessResult.Failure(GoogleAccessError.Unavailable),
            call.getCompleted(),
        )
        assertEquals(0, authorization.authorizeCalls)
        assertLogCarries("op=authorizeDrive", "error=Unavailable", "state=STARTED")
        assertNoAccountData()
      }

  @Test
  fun `an ApiException with a status logs the status but not its message`() = runTest {
    ShadowLog.clear()
    val failure = ApiException(Status(CommonStatusCodes.NETWORK_ERROR, "$EMAIL $SUBJECT $TOKEN"))
    val client = client(FakeAuthorization(Tasks.forException(failure)))
    client.attach(Robolectric.buildActivity(ComponentActivity::class.java).setup().get()) {}

    val result = settled { client.authorizeDrive(account) }

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Network), result)
    assertLogCarries("op=authorizeDrive", "error=Network", "state=RESUMED", "status=7")
    assertNoAccountData()
  }

  @Test
  fun `a call started while the activity is paused waits and succeeds once it resumes`() =
      runWaitTest { authorization, client, controller ->
        controller.pause()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        assertFalse(call.isCompleted)
        advanceTimeBy(RESUME_DELAY_MS)
        controller.resume()
        settle()

        assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(call.getCompleted())
        assertEquals(1, authorization.authorizeCalls)
      }

  @Test
  fun `an activity that never resumes within the bound ends as unavailable`() =
      runWaitTest { authorization, client, controller ->
        controller.pause()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        advanceTimeBy(RESUME_BOUND_MS + 1)
        settle()

        assertEquals(
            GoogleAccessResult.Failure(GoogleAccessError.Unavailable),
            call.getCompleted(),
        )
        assertEquals(0, authorization.authorizeCalls)
      }

  @Test
  fun `cancelling the caller during the wait runs nothing and frees the lock`() =
      runWaitTest { authorization, client, controller ->
        controller.pause()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        call.cancel()
        settle()
        controller.resume()
        val next = async { client.authorizeDrive(account) }
        settle()

        assertTrue(call.isCancelled)
        assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(next.getCompleted())
        assertEquals(1, authorization.authorizeCalls)
      }

  @Test
  fun `a resumed activity is used at once`() = runWaitTest { authorization, client, controller ->
    client.attach(controller.get()) {}

    val call = async { client.authorizeDrive(account) }
    settle()

    assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(call.getCompleted())
    assertEquals(1, authorization.authorizeCalls)
  }

  @Test
  fun `a finishing activity does not wait`() = runWaitTest { authorization, client, controller ->
    controller.pause()
    controller.get().finish()
    client.attach(controller.get()) {}

    val call = async { client.authorizeDrive(account) }
    settle()

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Unavailable), call.getCompleted())
    assertEquals(0, authorization.authorizeCalls)
  }

  @Test
  fun `an activity recreated during the wait is used once it resumes`() =
      runWaitTest { authorization, client, controller ->
        controller.pause()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        controller.stop().destroy()
        settle()
        advanceTimeBy(RESUME_DELAY_MS)
        client.detach(controller.get())
        val replacement = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        client.attach(replacement.get()) {}
        advanceTimeBy(RESUME_DELAY_MS)
        settle()

        assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(call.getCompleted())
        assertEquals(1, authorization.authorizeCalls)
      }

  @Test
  fun `a replacement that never arrives ends as unavailable at the one deadline`() =
      runWaitTest { authorization, client, controller ->
        controller.pause()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        controller.stop().destroy()
        client.detach(controller.get())
        advanceTimeBy(RESUME_BOUND_MS + 1)
        settle()

        assertEquals(
            GoogleAccessResult.Failure(GoogleAccessError.Unavailable),
            call.getCompleted(),
        )
        assertEquals(0, authorization.authorizeCalls)
      }

  @Test
  fun `consent is launched once after the activity resumes`() =
      runWaitTest(FakeAuthorization(Tasks.forResult(resolutionResult()))) { _, client, controller ->
        var launches = 0
        client.attach(controller.get()) { launches++ }

        val call = async { client.authorizeDrive(account) }
        runCurrent()
        controller.pause()
        settle()
        assertEquals(0, launches)
        assertFalse(call.isCompleted)
        controller.resume()
        settle()
        assertEquals(1, launches)
        client.onAuthorizationResult(ActivityResult(Activity.RESULT_OK, Intent()))
        settle()

        assertIs<GoogleAccessResult.Success<DriveAccessGrant>>(call.getCompleted())
        assertEquals(1, launches)
      }

  @Test
  fun `signing out during the consent wait launches nothing`() =
      runWaitTest(FakeAuthorization(Tasks.forResult(resolutionResult()))) { _, client, controller ->
        var launches = 0
        client.attach(controller.get()) { launches++ }

        val call = async { client.authorizeDrive(account) }
        runCurrent()
        controller.pause()
        settle()
        val signOut = async { client.signOut() }
        runCurrent()
        controller.resume()
        settle()

        assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Unavailable), call.getCompleted())
        assertEquals(0, launches)
        signOut.cancel()
      }

  @Test
  fun `a consent that is cancelled while offline is a network failure`() =
      runWaitTest(
          FakeAuthorization(Tasks.forResult(resolutionResult())),
          network = FakeNetworkMonitor(initial = false),
      ) { _, client, controller ->
        ShadowLog.clear()
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        client.onAuthorizationResult(ActivityResult(Activity.RESULT_CANCELED, null))
        settle()

        assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Network), call.getCompleted())
        assertLogCarries("op=authorizeDrive", "error=Network")
      }

  @Test
  fun `a consent that is cancelled while online stays cancelled`() =
      runWaitTest(FakeAuthorization(Tasks.forResult(resolutionResult()))) { _, client, controller ->
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        client.onAuthorizationResult(ActivityResult(Activity.RESULT_CANCELED, null))
        settle()

        assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Cancelled), call.getCompleted())
      }

  @Test
  fun `a sign in that Credential Manager cancels while offline is a network failure`() =
      runWaitTest(
          network = FakeNetworkMonitor(initial = false),
          credentials = CancellingCredentials(),
      ) { _, client, controller ->
        client.attach(controller.get()) {}

        val call = async { client.signIn() }
        settle()

        assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Network), call.getCompleted())
      }

  @Test
  fun `signing out during a pending consent stays cancelled while offline`() =
      runWaitTest(
          FakeAuthorization(Tasks.forResult(resolutionResult())),
          network = FakeNetworkMonitor(initial = false),
          credentials = CancellingCredentials(),
      ) { _, client, controller ->
        client.attach(controller.get()) {}

        val call = async { client.authorizeDrive(account) }
        settle()
        val signOut = async { client.signOut() }
        settle()

        assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Cancelled), call.getCompleted())
        assertIs<GoogleAccessResult.Success<Unit>>(signOut.getCompleted())
      }

  private fun resolutionResult(): AuthorizationResult =
      AuthorizationResult(
          null,
          null,
          null,
          emptyList(),
          null,
          PendingIntent.getActivity(
              ApplicationProvider.getApplicationContext<Application>(),
              0,
              Intent(),
              PendingIntent.FLAG_IMMUTABLE,
          ),
          Bundle(),
      )

  private fun runWaitTest(
      authorization: FakeAuthorization = FakeAuthorization(),
      network: NetworkMonitor = FakeNetworkMonitor(),
      credentials: CredentialManager =
          CredentialManager.create(ApplicationProvider.getApplicationContext<Application>()),
      body:
          suspend TestScope.(
              FakeAuthorization,
              AndroidGoogleAccessClient,
              ActivityController<ComponentActivity>,
          ) -> Unit,
  ) = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    try {
      val client =
          AndroidGoogleAccessClient(
              context = ApplicationProvider.getApplicationContext<Application>(),
              webClientId = "web$CLIENT_SUFFIX",
              mainDispatcher = dispatcher,
              network = network,
              credentials = credentials,
              authorization = authorization,
          )
      val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
      body(authorization, client, controller)
    } finally {
      Dispatchers.resetMain()
    }
  }

  private fun TestScope.settle() {
    repeat(SETTLE_PASSES) {
      shadowOf(Looper.getMainLooper()).idle()
      runCurrent()
    }
  }

  private fun TestScope.client(authorization: AuthorizationClient) =
      AndroidGoogleAccessClient(
          context = ApplicationProvider.getApplicationContext<Application>(),
          webClientId = "web$CLIENT_SUFFIX",
          mainDispatcher = UnconfinedTestDispatcher(testScheduler),
          network = FakeNetworkMonitor(),
          authorization = authorization,
      )

  /** Runs [call] to completion, idling the main looper that Play services Tasks deliver on. */
  private fun TestScope.settled(
      call: suspend () -> GoogleAccessResult<DriveAccessGrant>
  ): GoogleAccessResult<DriveAccessGrant> {
    val deferred = async { call() }
    repeat(SETTLE_PASSES) {
      shadowOf(Looper.getMainLooper()).idle()
      runCurrent()
    }
    return deferred.getCompleted()
  }

  private fun authLog(): List<String> = ShadowLog.getLogsForTag(AUTH_LOG_TAG).map { it.msg }

  private fun tokenless(): Task<AuthorizationResult> =
      Tasks.forResult(AuthorizationResult(null, null, null, emptyList(), null, null, Bundle()))

  private fun assertLogCarries(vararg fragments: String) {
    val log = authLog().single()
    fragments.forEach { assertTrue(log.contains(it), "missing $it in: $log") }
  }

  private fun assertNoAccountData() {
    val log = authLog().joinToString("\n")
    listOf(SUBJECT, EMAIL, DISPLAY_NAME, TOKEN, "example.com").forEach {
      assertFalse(log.contains(it), "log leaks $it: $log")
    }
  }

  private class CancellingCredentials :
      CredentialManager by CredentialManager.create(
          ApplicationProvider.getApplicationContext<Application>()
      ) {
    override suspend fun getCredential(
        context: Context,
        request: GetCredentialRequest,
    ): GetCredentialResponse = throw GetCredentialCancellationException()

    override suspend fun clearCredentialState(request: ClearCredentialStateRequest) = Unit
  }

  private class FakeAuthorization(
      private val outcome: Task<AuthorizationResult> =
          Tasks.forResult(
              AuthorizationResult(
                  null,
                  TOKEN,
                  null,
                  GoogleScopes.driveAccess.toList(),
                  null,
                  null,
                  Bundle(),
              )
          )
  ) : AuthorizationClient {
    var authorizeCalls = 0

    override fun authorize(request: AuthorizationRequest): Task<AuthorizationResult> {
      authorizeCalls++
      return outcome
    }

    override fun getAuthorizationResultFromIntent(data: Intent?): AuthorizationResult =
        AuthorizationResult(
            null,
            TOKEN,
            null,
            GoogleScopes.driveAccess.toList(),
            null,
            null,
            Bundle(),
        )

    override fun revokeAccess(request: RevokeAccessRequest): Task<Void> =
        throw UnsupportedOperationException()

    override fun clearToken(request: ClearTokenRequest): Task<Void> = Tasks.forResult(null)

    override fun getApiKey(): ApiKey<zba> = throw UnsupportedOperationException()
  }

  private companion object {
    const val SUBJECT = "subject-secret-123"
    const val EMAIL = "secret.person@example.com"
    const val DISPLAY_NAME = "Secret Person"
    const val TOKEN = "token-secret"
    const val CLIENT_SUFFIX = ".apps.googleusercontent.com"
    const val SETTLE_PASSES = 5
    const val RESUME_DELAY_MS = 200L
    const val RESUME_BOUND_MS = 5_000L
  }
}
