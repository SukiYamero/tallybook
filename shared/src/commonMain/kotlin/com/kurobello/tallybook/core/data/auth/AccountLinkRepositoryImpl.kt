package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.asLocalDataOutcome
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.RetainedDocument
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okio.IOException

class AccountLinkRepositoryImpl(
    private val deviceDataStore: DataStore<Preferences>,
    private val client: GoogleAccessClient,
    private val verifier: DriveAccessVerifier,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : AccountLinkRepository {

  override val googleAvailable: Boolean
    get() = client.isAvailable

  override val link: Flow<DataOutcome<AccountLink>> =
      deviceDataStore.data
          .map { it.toAccountLink() }
          // The device file also holds unrelated keys; their writes must not reset screen state.
          .distinctUntilChanged()
          .asLocalDataOutcome(failures, DataOperation.ACCOUNT_LINK_OBSERVE)

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = client.signIn()

  override suspend fun connectDrive(account: GoogleAccount): GoogleAccessResult<GoogleAccount> {
    val rejection = migrationRefusal(account) ?: verifyDrive(account)
    if (rejection != null) return rejection
    return when (edit(DataOperation.ACCOUNT_LINK_SET_GOOGLE) { it.storeGoogle(account) }) {
      is DataOutcome.Success -> GoogleAccessResult.Success(account)
      is DataOutcome.Failure -> GoogleAccessResult.Failure(GoogleAccessError.LocalStorage)
    }
  }

  // Defense in depth: reaching another account's sign-in already needs the sign-out the migration
  // lock refuses. Only a switch away from the linked account reads the retained store.
  private suspend fun migrationRefusal(account: GoogleAccount): GoogleAccessResult.Failure? =
      try {
        migrationRefusal(account, deviceDataStore.data.first())
      } catch (error: IOException) {
        failures.onFailure(DataOperation.ACCOUNT_LINK_OBSERVE, error)
        GoogleAccessResult.Failure(GoogleAccessError.LocalStorage)
      }

  private fun migrationRefusal(
      account: GoogleAccount,
      stored: Preferences,
  ): GoogleAccessResult.Failure? {
    val linked = (stored.toAccountLink() as? AccountLink.Google)?.account
    if (linked == null || linked.subject == account.subject) return null
    return when (val retained = RetainedDocument.read(stored)) {
      is DataOutcome.Failure -> GoogleAccessResult.Failure(GoogleAccessError.LocalStorage)
      is DataOutcome.Success ->
          GoogleAccessResult.Failure(GoogleAccessError.MigrationPending).takeIf {
            retained.data.recordOf(linked.subject)?.guestClaim == GuestClaim.Moved
          }
    }
  }

  private suspend fun verifyDrive(account: GoogleAccount): GoogleAccessResult.Failure? {
    val verification =
        when (val authorization = client.authorizeDrive(account)) {
          is GoogleAccessResult.Failure -> authorization
          is GoogleAccessResult.Success -> verifier.verify(account, authorization.value)
        }
    return verification as? GoogleAccessResult.Failure
  }

  override suspend fun continueAsGuest(): DataOutcome<Unit> =
      edit(DataOperation.ACCOUNT_LINK_SET_GUEST) { it.storeGuest() }

  // A failed native clear must not keep the person linked: the stored link is what the app honors.
  override suspend fun signOut(): DataOutcome<Unit> {
    client.signOut()
    return edit(DataOperation.ACCOUNT_LINK_CLEAR) { it.clearLink() }
  }

  override suspend fun clearCredentials(): GoogleAccessResult<Unit> = client.signOut()

  private suspend fun edit(
      operation: DataOperation,
      transform: (MutablePreferences) -> Unit,
  ): DataOutcome<Unit> =
      try {
        failures.onWrite(operation)
        deviceDataStore.edit(transform)
        DataOutcome.Success(Unit)
      } catch (error: IOException) {
        failures.onFailure(operation, error)
        DataOutcome.Failure(DataError.Local(error))
      }

  internal companion object {
    private val MODE_KEY = stringPreferencesKey("account_link_mode")
    private val SUBJECT_KEY = stringPreferencesKey("account_link_google_subject")
    private val EMAIL_KEY = stringPreferencesKey("account_link_google_email")
    private val DISPLAY_NAME_KEY = stringPreferencesKey("account_link_google_display_name")
    private const val MODE_GUEST = "guest"
    private const val MODE_GOOGLE = "google"

    // An unreadable Google record falls back to guest: the local data is guest-owned until a
    // verified link exists, and asking again at every launch would hide that data behind
    // onboarding.
    private fun Preferences.toAccountLink(): AccountLink =
        when (this[MODE_KEY]) {
          null -> AccountLink.Undecided
          MODE_GOOGLE -> storedAccount()?.let(AccountLink::Google) ?: AccountLink.Guest
          else -> AccountLink.Guest
        }

    private fun Preferences.storedAccount(): GoogleAccount? {
      val subject = this[SUBJECT_KEY]?.takeIf(String::isNotBlank)
      val email = this[EMAIL_KEY]?.takeIf(String::isNotBlank)
      return if (subject == null || email == null) null
      else GoogleAccount(subject, email, this[DISPLAY_NAME_KEY])
    }

    // A new sign-in supersedes the sign-out an erasure owed, in the same write as the link: a
    // later recovery must not sign the new link out, and a failed link must not drop the flag.
    private fun MutablePreferences.storeGoogle(account: GoogleAccount) {
      remove(RetainedDocument.SIGN_OUT_PENDING_KEY)
      this[MODE_KEY] = MODE_GOOGLE
      this[SUBJECT_KEY] = account.subject
      this[EMAIL_KEY] = account.email
      val displayName = account.displayName
      if (displayName == null) remove(DISPLAY_NAME_KEY) else this[DISPLAY_NAME_KEY] = displayName
    }

    private fun MutablePreferences.storeGuest() {
      this[MODE_KEY] = MODE_GUEST
      clearAccount()
    }

    /**
     * Makes the link a guest link only while it is still [subject]'s, so a person who signed into
     * another account meanwhile stays signed in to it. Meant to run in the edit that removes the
     * subject's record, so no state shows the account linked without its data.
     */
    fun MutablePreferences.landAsGuestIfLinkedTo(subject: String) {
      if (this[MODE_KEY] == MODE_GOOGLE && this[SUBJECT_KEY] == subject) storeGuest()
    }

    private fun MutablePreferences.clearLink() {
      remove(MODE_KEY)
      clearAccount()
    }

    private fun MutablePreferences.clearAccount() {
      remove(SUBJECT_KEY)
      remove(EMAIL_KEY)
      remove(DISPLAY_NAME_KEY)
    }
  }
}
