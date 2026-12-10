package com.kurobello.tallybook.core.data.auth

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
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
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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

  private fun TestScope.client(authorization: AuthorizationClient) =
      AndroidGoogleAccessClient(
          context = ApplicationProvider.getApplicationContext<Application>(),
          webClientId = "web$CLIENT_SUFFIX",
          mainDispatcher = UnconfinedTestDispatcher(testScheduler),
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
    override fun authorize(request: AuthorizationRequest): Task<AuthorizationResult> = outcome

    override fun getAuthorizationResultFromIntent(data: Intent?): AuthorizationResult =
        throw UnsupportedOperationException()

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
  }
}
