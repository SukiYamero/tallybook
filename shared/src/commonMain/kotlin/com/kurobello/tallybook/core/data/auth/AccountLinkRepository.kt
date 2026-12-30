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

  /**
   * The account the person picked and then left unlinked, so Profile can go straight back to it. It
   * is never a link; an unreadable one reads as none.
   */
  suspend fun suggestedAccount(): GoogleAccount?

  /** Remembers [account] as picked but not linked; the link is left as it is. */
  suspend fun suggestAccount(account: GoogleAccount): DataOutcome<Unit>

  suspend fun signIn(): GoogleAccessResult<GoogleAccount>

  /** Requests Drive access for [account], verifies it end to end and only then links it. */
  suspend fun connectDrive(account: GoogleAccount): GoogleAccessResult<GoogleAccount>

  /** Stores the guest choice and replaces the suggestion with [suggested] in one write. */
  suspend fun continueAsGuest(suggested: GoogleAccount? = null): DataOutcome<Unit>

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
