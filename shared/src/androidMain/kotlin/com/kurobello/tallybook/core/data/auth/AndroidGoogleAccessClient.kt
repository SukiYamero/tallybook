package com.kurobello.tallybook.core.data.auth

import android.accounts.Account
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.lifecycle.Lifecycle
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

private const val CLIENT_ID_SUFFIX = ".apps.googleusercontent.com"
private const val GOOGLE_ACCOUNT_TYPE = "com.google"

/**
 * Application-lifetime client: the native UI needs the live Activity, which [GoogleAccessHost]
 * attaches and detaches around each Activity instance. A consent screen still open across an
 * Activity recreation reports to the recreated Activity's launcher, which completes the same
 * pending request.
 */
internal class AndroidGoogleAccessClient(
    context: Context,
    private val webClientId: String,
    private val mainDispatcher: CoroutineDispatcher,
) : GoogleAccessClient {
  private val credentials = CredentialManager.create(context)
  private val authorization: AuthorizationClient = Identity.getAuthorizationClient(context)
  private val operation = Mutex()
  private var host: Host? = null
  private var pendingAuthorization: CompletableDeferred<Intent?>? = null
  private var issuedToken: String? = null

  override val isAvailable: Boolean = true

  fun attach(activity: ComponentActivity, launch: (IntentSenderRequest) -> Unit) {
    host = Host(activity, launch)
  }

  fun detach(activity: ComponentActivity) {
    if (host?.activity === activity) host = null
  }

  fun onAuthorizationResult(result: ActivityResult) {
    val pending = pendingAuthorization ?: return
    pendingAuthorization = null
    if (result.resultCode == Activity.RESULT_OK) pending.complete(result.data)
    else pending.completeExceptionally(NativeCancellation())
  }

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = guarded { activity ->
    if (!webClientId.endsWith(CLIENT_ID_SUFFIX)) {
      return@guarded GoogleAccessResult.Failure(GoogleAccessError.ConfigurationMissing)
    }
    val option = GetSignInWithGoogleOption.Builder(webClientId).build()
    val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
    val custom = credentials.getCredential(activity, request).credential as? CustomCredential
    if (custom?.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
      return@guarded GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
    }
    val google = GoogleIdTokenCredential.createFrom(custom.data)
    val email = google.email
    if (google.uniqueId.isBlank() || email.isNullOrBlank()) {
      GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
    } else {
      GoogleAccessResult.Success(GoogleAccount(google.uniqueId, email, google.displayName))
    }
  }

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> = guarded {
    val request =
        AuthorizationRequest.builder()
            .setAccount(Account(account.email, GOOGLE_ACCOUNT_TYPE))
            .setRequestedScopes(GoogleScopes.driveAccess.map(::Scope))
            .build()
    val result = resolve(authorization.authorize(request).await())
    val token = result.accessToken
    if (token.isNullOrBlank()) {
      GoogleAccessResult.Failure(GoogleAccessError.Unauthorized)
    } else {
      issuedToken = token
      GoogleAccessResult.Success(DriveAccessGrant(token, result.grantedScopes.toSet()))
    }
  }

  override suspend fun signOut(): GoogleAccessResult<Unit> =
      withContext(mainDispatcher) {
        try {
          credentials.clearCredentialState(ClearCredentialStateRequest())
          issuedToken?.let { token ->
            authorization.clearToken(ClearTokenRequest.builder().setToken(token).build()).await()
          }
          issuedToken = null
          GoogleAccessResult.Success(Unit)
        } catch (_: ClearCredentialException) {
          GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
        } catch (error: ApiException) {
          GoogleAccessResult.Failure(googleApiError(error.statusCode))
        }
      }

  override suspend fun clearToken(grant: DriveAccessGrant): GoogleAccessResult<Unit> =
      withContext(mainDispatcher) {
        try {
          val request = ClearTokenRequest.builder().setToken(grant.accessToken).build()
          authorization.clearToken(request).await()
          if (issuedToken == grant.accessToken) issuedToken = null
          GoogleAccessResult.Success(Unit)
        } catch (error: ApiException) {
          GoogleAccessResult.Failure(googleApiError(error.statusCode))
        }
      }

  private suspend fun resolve(result: AuthorizationResult): AuthorizationResult {
    if (!result.hasResolution()) return result
    val intent = result.pendingIntent ?: throw NativeInvalidResponse()
    val pending = CompletableDeferred<Intent?>()
    pendingAuthorization = pending
    val request = IntentSenderRequest.Builder(intent.intentSender).build()
    if (!launchConsent(presentableHost()?.launch, request)) throw NativeUnavailable()
    val data =
        try {
          pending.await()
        } finally {
          if (pendingAuthorization === pending) pendingAuthorization = null
        }
    return authorization.getAuthorizationResultFromIntent(data)
  }

  private suspend fun <T> guarded(
      block: suspend (ComponentActivity) -> GoogleAccessResult<T>
  ): GoogleAccessResult<T> =
      withContext(mainDispatcher) {
        val activity =
            presentableHost()?.activity
                ?: return@withContext GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
        if (!operation.tryLock()) {
          return@withContext GoogleAccessResult.Failure(GoogleAccessError.Busy)
        }
        try {
          block(activity)
        } catch (_: NativeCancellation) {
          GoogleAccessResult.Failure(GoogleAccessError.Cancelled)
        } catch (_: NativeUnavailable) {
          GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
        } catch (_: NativeInvalidResponse) {
          GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
        } catch (_: GetCredentialCancellationException) {
          GoogleAccessResult.Failure(GoogleAccessError.Cancelled)
        } catch (_: GetCredentialException) {
          GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
        } catch (_: GoogleIdTokenParsingException) {
          GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
        } catch (error: ApiException) {
          GoogleAccessResult.Failure(googleApiError(error.statusCode))
        } finally {
          operation.unlock()
        }
      }

  private fun presentableHost(): Host? = host?.takeIf { (activity) ->
    !activity.isFinishing &&
        !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
  }

  private data class Host(
      val activity: ComponentActivity,
      val launch: (IntentSenderRequest) -> Unit,
  )
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
  addOnSuccessListener { value -> if (continuation.isActive) continuation.resume(value) }
  addOnFailureListener { error ->
    if (continuation.isActive) continuation.resumeWithException(error)
  }
  addOnCanceledListener { continuation.cancel() }
}

private fun launchConsent(
    launch: ((IntentSenderRequest) -> Unit)?,
    request: IntentSenderRequest,
): Boolean {
  if (launch == null) return false
  return try {
    launch(request)
    true
  } catch (_: ActivityNotFoundException) {
    false
  } catch (_: IllegalStateException) {
    false
  }
}

private fun googleApiError(status: Int): GoogleAccessError =
    when (status) {
      CommonStatusCodes.CANCELED -> GoogleAccessError.Cancelled
      CommonStatusCodes.NETWORK_ERROR,
      CommonStatusCodes.TIMEOUT -> GoogleAccessError.Network
      CommonStatusCodes.DEVELOPER_ERROR -> GoogleAccessError.ConfigurationMissing
      CommonStatusCodes.SIGN_IN_REQUIRED -> GoogleAccessError.Unauthorized
      else -> GoogleAccessError.PermissionDenied
    }

private class NativeCancellation : Exception()

private class NativeUnavailable : Exception()

private class NativeInvalidResponse : Exception()
