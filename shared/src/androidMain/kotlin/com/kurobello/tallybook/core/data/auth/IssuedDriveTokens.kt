package com.kurobello.tallybook.core.data.auth

import android.accounts.Account
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext

private const val GOOGLE_ACCOUNT_TYPE = "com.google"

/**
 * The Drive tokens this process obtained from Play services, silently or through consent. Every
 * member runs on [mainDispatcher], which serializes access to [issuedToken].
 */
internal class IssuedDriveTokens(
    private val authorization: AuthorizationClient,
    private val mainDispatcher: CoroutineDispatcher,
) {
  // Silent authorizations run here, not in the caller, so sign-out can cancel and await them.
  private val silentAttempts = CoroutineScope(SupervisorJob() + mainDispatcher)
  private var issuedToken: String? = null

  fun driveRequest(account: GoogleAccount): AuthorizationRequest =
      AuthorizationRequest.builder()
          .setAccount(Account(account.email, GOOGLE_ACCOUNT_TYPE))
          .setRequestedScopes(GoogleScopes.driveAccess.map(::Scope))
          .build()

  fun record(token: String) {
    issuedToken = token
  }

  suspend fun silent(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      withContext(mainDispatcher) {
        val attempt = silentAttempts.async { authorizeSilently(account) }
        try {
          attempt.await()
        } catch (_: CancellationException) {
          attempt.cancel()
          // Cancelled by sign-out, not by the caller: report it instead of cancelling the caller.
          currentCoroutineContext().ensureActive()
          GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
        }
      }

  /** Cancels silent authorizations and waits until none can still deliver a token. */
  suspend fun cancelSilent() {
    val attempts = silentAttempts.coroutineContext.job.children.toList()
    attempts.forEach { it.cancel() }
    attempts.joinAll()
  }

  /** Best effort and not cancellable: a rejected token must not stay in Play services' cache. */
  suspend fun evict(token: String) {
    withContext(mainDispatcher + NonCancellable) {
      if (issuedToken == token) issuedToken = null
      try {
        authorization.clearToken(clearTokenRequest(token)).await()
      } catch (_: ApiException) {
        // A token that stays cached is rejected again and ends as ConsentRequired.
      }
    }
  }

  /** Throws [ApiException] when Play services cannot clear the token. */
  suspend fun evictIssued() {
    issuedToken?.let { authorization.clearToken(clearTokenRequest(it)).await() }
    issuedToken = null
  }

  private suspend fun authorizeSilently(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> =
      try {
        val result = authorization.authorize(driveRequest(account)).await()
        silentGrantOutcome(result.hasResolution(), result.accessToken, result.grantedScopes.toSet())
            .also { outcome ->
              if (outcome is GoogleAccessResult.Success) record(outcome.value.accessToken)
            }
      } catch (_: NativeCancellation) {
        GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
      } catch (error: ApiException) {
        GoogleAccessResult.Failure(silentApiError(error.statusCode))
      }
}

private fun clearTokenRequest(token: String): ClearTokenRequest =
    ClearTokenRequest.builder().setToken(token).build()

/**
 * A pending resolution, or a grant missing a Drive scope, means consent is needed; the silent path
 * never launches it.
 */
internal fun silentGrantOutcome(
    hasResolution: Boolean,
    accessToken: String?,
    grantedScopes: Set<String>,
): GoogleAccessResult<DriveAccessGrant> =
    when {
      hasResolution || !grantedScopes.containsAll(GoogleScopes.driveAccess) ->
          GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
      accessToken.isNullOrBlank() -> GoogleAccessResult.Failure(GoogleAccessError.Unauthorized)
      else -> GoogleAccessResult.Success(DriveAccessGrant(accessToken, grantedScopes))
    }

internal fun silentApiError(status: Int): GoogleAccessError =
    if (status == CommonStatusCodes.SIGN_IN_REQUIRED) GoogleAccessError.ConsentRequired
    else googleApiError(status)
