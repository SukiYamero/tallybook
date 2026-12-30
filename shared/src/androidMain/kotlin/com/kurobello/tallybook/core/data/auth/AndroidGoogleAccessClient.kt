package com.kurobello.tallybook.core.data.auth

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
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
import androidx.lifecycle.LifecycleDestroyedException
import androidx.lifecycle.withStateAtLeast
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val RESUME_WAIT = 5.seconds
private val HOST_POLL = 50.milliseconds

private const val CLIENT_ID_SUFFIX = ".apps.googleusercontent.com"

internal const val AUTH_LOG_TAG = "TallybookAuth"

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
    private val network: NetworkMonitor,
    private val credentials: CredentialManager = CredentialManager.create(context),
    private val authorization: AuthorizationClient = Identity.getAuthorizationClient(context),
) : GoogleAccessClient {
  private val tokens = IssuedDriveTokens(authorization, mainDispatcher)
  private val operation = Mutex()
  private var host: Host? = null
  private var pendingAuthorization: CompletableDeferred<Intent?>? = null
  private var signingOut = false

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

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
      guarded("signIn") { activity ->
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
  ): GoogleAccessResult<DriveAccessGrant> =
      guarded("authorizeDrive") {
        val result = resolve(authorization.authorize(tokens.driveRequest(account)).await())
        val token = result.accessToken
        if (token.isNullOrBlank()) {
          GoogleAccessResult.Failure(GoogleAccessError.Unauthorized)
        } else {
          tokens.record(token)
          GoogleAccessResult.Success(DriveAccessGrant(token, result.grantedScopes.toSet()))
        }
      }

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      withContext(mainDispatcher) {
        if (signingOut) GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
        else tokens.silent(account)
      }

  override suspend fun invalidate(grant: DriveAccessGrant) = tokens.evict(grant.accessToken)

  // Ends every authorization still waiting on consent or on Play services, then waits for the
  // interactive operation that owned them, so none can hand out a token after the state is cleared.
  override suspend fun signOut(): GoogleAccessResult<Unit> =
      withContext(mainDispatcher) {
        signingOut = true
        try {
          pendingAuthorization?.completeExceptionally(NativeCancellation())
          tokens.cancelSilent()
          operation.withLock {
            try {
              credentials.clearCredentialState(ClearCredentialStateRequest())
              tokens.evictIssued()
              GoogleAccessResult.Success(Unit)
            } catch (_: ClearCredentialException) {
              GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
            } catch (error: ApiException) {
              GoogleAccessResult.Failure(googleApiError(error.statusCode))
            }
          }
        } finally {
          signingOut = false
        }
      }

  private suspend fun resolve(result: AuthorizationResult): AuthorizationResult {
    if (!result.hasResolution()) return result
    val intent = result.pendingIntent ?: throw NativeInvalidResponse()
    val presentable = awaitPresentable { host }
    val launch = host?.takeIf { it.activity === presentable && !signingOut }?.launch
    val pending = CompletableDeferred<Intent?>()
    pendingAuthorization = pending
    val request = IntentSenderRequest.Builder(intent.intentSender).build()
    if (!launchConsent(launch, request)) throw NativeUnavailable()
    val data =
        try {
          pending.await()
        } finally {
          if (pendingAuthorization === pending) pendingAuthorization = null
        }
    return authorization.getAuthorizationResultFromIntent(data)
  }

  private suspend fun <T> guarded(
      name: String,
      block: suspend (ComponentActivity) -> GoogleAccessResult<T>,
  ): GoogleAccessResult<T> =
      withContext(mainDispatcher) {
        var apiStatus: Int? = null
        val result =
            when {
              signingOut -> GoogleAccessResult.Failure(GoogleAccessError.Busy)
              host.let { it == null || it.isEnding() } ->
                  GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
              !operation.tryLock() -> GoogleAccessResult.Failure(GoogleAccessError.Busy)
              else ->
                  try {
                    // After tryLock: a Busy call never waits, and two calls cannot both wait and
                    // race.
                    val activity = awaitPresentable { host }
                    if (activity == null || signingOut) {
                      GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
                    } else {
                      val outcome = mapNativeFailures({ apiStatus = it }) { block(activity) }
                      explainCancellation(outcome, network, bySignOut = signingOut)
                    }
                  } finally {
                    operation.unlock()
                  }
            }
        if (result is GoogleAccessResult.Failure) {
          logInteractiveFailure(name, result.error, apiStatus, host)
        }
        result
      }
}

private inline fun <T> mapNativeFailures(
    onApiStatus: (Int) -> Unit,
    block: () -> GoogleAccessResult<T>,
): GoogleAccessResult<T> =
    try {
      block()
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
      onApiStatus(error.statusCode)
      GoogleAccessResult.Failure(googleApiError(error.statusCode))
    }

// Play services reports a lost connection as a cancellation.
private suspend fun <T> explainCancellation(
    result: GoogleAccessResult<T>,
    network: NetworkMonitor,
    bySignOut: Boolean,
): GoogleAccessResult<T> {
  val cancelled = GoogleAccessResult.Failure(GoogleAccessError.Cancelled)
  if (result != cancelled || bySignOut || network.currentlyAvailable()) return result
  return GoogleAccessResult.Failure(GoogleAccessError.Network)
}

/**
 * One Info line per failed interactive operation, so a device log shows why Google was never
 * reached. It names only the operation, the error category, a numeric Play services status and the
 * host lifecycle state: never an account, subject, token or message text.
 */
private fun logInteractiveFailure(
    name: String,
    error: GoogleAccessError,
    apiStatus: Int?,
    host: Host?,
) {
  val state = host?.activity?.lifecycle?.currentState?.name ?: "none"
  val status = apiStatus?.let { " status=$it" }.orEmpty()
  Log.i(
      AUTH_LOG_TAG,
      "op=$name error=$error state=$state" +
          " finishing=${host?.activity?.isFinishing ?: false}" +
          " destroyed=${host?.activity?.isDestroyed ?: false}$status",
  )
}

private data class Host(
    val activity: ComponentActivity,
    val launch: (IntentSenderRequest) -> Unit,
) {
  fun isEnding(): Boolean = activity.isFinishing || activity.isDestroyed

  fun isPresentable(): Boolean =
      !isEnding() && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
}

/**
 * Just after a Google screen closes the activity is briefly not RESUMED, and a configuration change
 * briefly leaves no usable host, so an interactive call waits for a resumed host against one
 * deadline instead of refusing. [currentHost] is read afresh on every pass because the activity may
 * have been recreated.
 */
private suspend fun awaitPresentable(currentHost: () -> Host?): ComponentActivity? =
    withTimeoutOrNull(RESUME_WAIT) {
      var presentable: ComponentActivity? = null
      while (presentable == null) {
        val waiting = currentHost()
        when {
          waiting == null || waiting.isEnding() -> delay(HOST_POLL)
          waiting.isPresentable() -> presentable = waiting.activity
          else ->
              try {
                waiting.activity.lifecycle.withStateAtLeast(Lifecycle.State.RESUMED) {}
              } catch (_: LifecycleDestroyedException) {
                // Destroyed while waiting: the next pass looks for its replacement.
              }
        }
      }
      presentable
    }

internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
  addOnSuccessListener { value -> if (continuation.isActive) continuation.resume(value) }
  addOnFailureListener { error ->
    if (continuation.isActive) continuation.resumeWithException(error)
  }
  addOnCanceledListener {
    if (continuation.isActive) continuation.resumeWithException(NativeCancellation())
  }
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

internal fun googleApiError(status: Int): GoogleAccessError =
    when (status) {
      CommonStatusCodes.CANCELED -> GoogleAccessError.Cancelled
      CommonStatusCodes.NETWORK_ERROR,
      CommonStatusCodes.TIMEOUT -> GoogleAccessError.Network
      CommonStatusCodes.DEVELOPER_ERROR -> GoogleAccessError.ConfigurationMissing
      CommonStatusCodes.SIGN_IN_REQUIRED -> GoogleAccessError.Unauthorized
      else -> GoogleAccessError.PermissionDenied
    }

internal class NativeCancellation : Exception()

private class NativeUnavailable : Exception()

private class NativeInvalidResponse : Exception()
