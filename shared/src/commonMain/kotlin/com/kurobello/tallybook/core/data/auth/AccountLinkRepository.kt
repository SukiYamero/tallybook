package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import kotlinx.coroutines.flow.Flow

/**
 * Device-scoped record of whether this installation is used as a guest or with a Google account.
 * Credentials and tokens stay with the platform SDK; only the account identity is stored.
 */
interface AccountLinkRepository {
  val googleAvailable: Boolean

  val link: Flow<DataOutcome<AccountLink>>

  suspend fun signIn(): GoogleAccessResult<GoogleAccount>

  /** Requests Drive access for [account], verifies it end to end and only then links it. */
  suspend fun connectDrive(account: GoogleAccount): GoogleAccessResult<GoogleAccount>

  suspend fun continueAsGuest(): DataOutcome<Unit>

  /**
   * Clears the platform credential state and the stored link, so the app asks again how it is used;
   * no dataset is touched.
   */
  suspend fun signOut(): DataOutcome<Unit>

  /**
   * Clears only the platform credential state and the tokens it issued; the stored link is left as
   * it is. It is local-only, and a failure is not an error for the app, which honors the stored
   * link; the result tells a caller that owes the clear whether to retry.
   */
  suspend fun clearCredentials(): GoogleAccessResult<Unit>
}
