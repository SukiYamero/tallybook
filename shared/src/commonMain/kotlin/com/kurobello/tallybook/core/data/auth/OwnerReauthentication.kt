package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Fresh, interactive proof that the person at the phone holds the owner account of a dataset, asked
 * before destroying that account's data. Must start from a foreground user action. It writes no
 * link and keeps no token: later Drive calls obtain theirs through [VerifiedDriveTokens].
 */
class OwnerReauthentication(
    private val client: GoogleAccessClient,
    private val verifier: DriveAccessVerifier,
) {

  /**
   * [GoogleAccessError.CleanupPending] means the check passed but its temporary Drive file is still
   * there; it is passed through so the caller can offer a retry instead of treating it as success.
   */
  suspend fun confirm(owner: Dataset.Google): GoogleAccessResult<GoogleAccount> =
      when (val chosen = client.signIn()) {
        is GoogleAccessResult.Failure -> chosen
        is GoogleAccessResult.Success ->
            // Checked before authorizing so a wrong account is never shown a Drive consent screen.
            if (chosen.value.subject == owner.subject) {
              authorizeAndVerify(chosen.value)
            } else {
              GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch)
            }
      }

  // Silent first: the picker's own screen may still be closing, and a grant that already exists
  // needs no second Google screen. Only missing consent falls back to the interactive call.
  private suspend fun authorizeAndVerify(
      account: GoogleAccount,
      retried: Boolean = false,
  ): GoogleAccessResult<GoogleAccount> =
      when (val authorization = driveGrant(account)) {
        is GoogleAccessResult.Failure -> authorization
        is GoogleAccessResult.Success ->
            when (val verification = verifier.verify(account, authorization.value)) {
              is GoogleAccessResult.Success -> GoogleAccessResult.Success(account)
              is GoogleAccessResult.Failure ->
                  // A stale platform-cached token fails verification too; one fresh grant settles
                  // it.
                  if (verification.error == GoogleAccessError.Unauthorized && !retried) {
                    withContext(NonCancellable) { client.invalidate(authorization.value) }
                    authorizeAndVerify(account, retried = true)
                  } else {
                    verification
                  }
            }
      }

  private suspend fun driveGrant(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> {
    val silent = client.driveToken(account)
    val needsConsent =
        silent is GoogleAccessResult.Failure && silent.error == GoogleAccessError.ConsentRequired
    return if (needsConsent) client.authorizeDrive(account) else silent
  }
}
