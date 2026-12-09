package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.userInfoSubject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What [VerifiedDriveTokens.withGrant] reports: no token, or the Drive call's own result. */
internal sealed interface DriveCall<out T> {
  data class NoToken(val error: GoogleAccessError) : DriveCall<Nothing>

  data class Completed<out T>(val result: GoogleApiResult<T>) : DriveCall<T>
}

/**
 * Silent Drive tokens proven to belong to a dataset's owner. A grant is handed out only after
 * UserInfo `sub` equals the owner's subject, and that check runs once per issued token: later calls
 * reuse the verified grant until [invalidate] drops it (a server `401`). Grants live in memory
 * only.
 *
 * One call at a time touches the platform client or UserInfo, so concurrent callers share a single
 * authorization. The cache is written only after a successful check, so a cancelled caller leaves
 * nothing half-verified behind.
 */
internal class VerifiedDriveTokens(
    private val client: GoogleAccessClient,
    private val links: AccountLinkRepository,
    private val userInfo: GoogleApiTransport,
) {
  private val lock = Mutex()
  private val verified = mutableMapOf<String, DriveAccessGrant>()

  /**
   * The grant for [owner], silently. The account comes from the link, which must still be this
   * owner's; any other state is [GoogleAccessError.IdentityMismatch], and missing consent is
   * [GoogleAccessError.ConsentRequired].
   */
  suspend fun forOwner(owner: Dataset.Google): GoogleAccessResult<DriveAccessGrant> =
      when (val account = linkedAccount(owner)) {
        is GoogleAccessResult.Failure -> account
        is GoogleAccessResult.Success ->
            lock.withLock {
              val cached: GoogleAccessResult<DriveAccessGrant>? =
                  verified[owner.subject]?.let { GoogleAccessResult.Success(it) }
              cached ?: issueVerified(account.value, owner, retried = false)
            }
      }

  /**
   * Runs [call] with the owner's grant. A `401` invalidates the grant and retries once with a fresh
   * one; a second `401` is returned as is.
   */
  suspend fun <T> withGrant(
      owner: Dataset.Google,
      call: suspend (DriveAccessGrant) -> GoogleApiResult<T>,
  ): DriveCall<T> =
      when (val first = forOwner(owner)) {
        is GoogleAccessResult.Failure -> DriveCall.NoToken(first.error)
        is GoogleAccessResult.Success -> {
          val result = call(first.value)
          if (result.isUnauthorized()) {
            invalidate(first.value)
            retryWithFreshGrant(owner, call)
          } else {
            DriveCall.Completed(result)
          }
        }
      }

  /** Drops [grant] from the cache and from the platform's token cache; a replaced grant is kept. */
  suspend fun invalidate(grant: DriveAccessGrant) {
    val dropped = lock.withLock {
      verified.entries.removeAll { it.value.accessToken == grant.accessToken }
    }
    // A cancelled caller must not leave the rejected token in the platform cache.
    if (dropped) withContext(NonCancellable) { client.invalidate(grant) }
  }

  private suspend fun <T> retryWithFreshGrant(
      owner: Dataset.Google,
      call: suspend (DriveAccessGrant) -> GoogleApiResult<T>,
  ): DriveCall<T> =
      when (val retry = forOwner(owner)) {
        is GoogleAccessResult.Failure -> DriveCall.NoToken(retry.error)
        is GoogleAccessResult.Success -> DriveCall.Completed(call(retry.value))
      }

  private suspend fun linkedAccount(owner: Dataset.Google): GoogleAccessResult<GoogleAccount> =
      when (val link = links.link.first()) {
        is DataOutcome.Failure -> GoogleAccessResult.Failure(GoogleAccessError.LocalStorage)
        is DataOutcome.Success -> {
          val account = (link.data as? AccountLink.Google)?.account
          if (account != null && account.subject == owner.subject) {
            GoogleAccessResult.Success(account)
          } else {
            GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch)
          }
        }
      }

  private fun GoogleApiResult<*>.isUnauthorized(): Boolean =
      this is GoogleApiResult.Failure && error == GoogleApiError.Unauthorized

  private suspend fun issueVerified(
      account: GoogleAccount,
      owner: Dataset.Google,
      retried: Boolean,
  ): GoogleAccessResult<DriveAccessGrant> =
      when (val issued = client.driveToken(account)) {
        is GoogleAccessResult.Failure -> issued
        is GoogleAccessResult.Success -> checkOwner(issued.value, account, owner, retried)
      }

  private suspend fun checkOwner(
      grant: DriveAccessGrant,
      account: GoogleAccount,
      owner: Dataset.Google,
      retried: Boolean,
  ): GoogleAccessResult<DriveAccessGrant> =
      if (!grant.grantedScopes.containsAll(GoogleScopes.driveAccess)) {
        GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
      } else {
        when (val subject = userInfo.userInfoSubject(grant)) {
          is GoogleAccessResult.Success ->
              if (subject.value == owner.subject) {
                verified[owner.subject] = grant
                GoogleAccessResult.Success(grant)
              } else {
                GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch)
              }
          is GoogleAccessResult.Failure ->
              // A stale platform-cached token fails UserInfo too; one fresh token settles it.
              if (subject.error == GoogleAccessError.Unauthorized && !retried) {
                withContext(NonCancellable) { client.invalidate(grant) }
                issueVerified(account, owner, retried = true)
              } else {
                subject
              }
        }
      }
}
