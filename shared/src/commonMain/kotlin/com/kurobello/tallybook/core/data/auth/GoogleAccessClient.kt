package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount

/**
 * Native Google sign-in and Drive authorization. Implementations present platform UI, so calls must
 * start from a foreground user action.
 */
interface GoogleAccessClient {
  val isAvailable: Boolean

  suspend fun signIn(): GoogleAccessResult<GoogleAccount>

  suspend fun authorizeDrive(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant>

  /**
   * A Drive token for an account whose consent was already granted. Never presents UI, so it is
   * safe from the sync path; when consent is missing or stale the result is
   * [GoogleAccessError.ConsentRequired].
   */
  suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant>

  /** Evicts a token the server rejected, so the next [driveToken] issues a fresh one. */
  suspend fun invalidate(grant: DriveAccessGrant)

  suspend fun signOut(): GoogleAccessResult<Unit>

  object Unsupported : GoogleAccessClient {
    override val isAvailable: Boolean = false

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = unavailable

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> = unavailable

    override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
        unavailable

    override suspend fun invalidate(grant: DriveAccessGrant) = Unit

    override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)

    private val unavailable = GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
  }
}
