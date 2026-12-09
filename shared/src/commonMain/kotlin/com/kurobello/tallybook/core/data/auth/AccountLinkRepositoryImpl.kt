package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.asLocalDataOutcome
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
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
    private val retainedDatasets: RetainedDatasetRepository,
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
    val rejection =
        retainedConflict(account)?.let { GoogleAccessResult.Failure(it) } ?: verifyDrive(account)
    if (rejection != null) return rejection
    return when (edit(DataOperation.ACCOUNT_LINK_SET_GOOGLE) { it.storeGoogle(account) }) {
      is DataOutcome.Success -> GoogleAccessResult.Success(account)
      is DataOutcome.Failure -> GoogleAccessResult.Failure(GoogleAccessError.LocalStorage)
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

  // Read before asking Google for anything: an unreadable record must not look like an empty slot,
  // and linking another account would open its dataset over the one this device retains.
  private suspend fun retainedConflict(account: GoogleAccount): GoogleAccessError? =
      when (val retained = retainedDatasets.state.first()) {
        is DataOutcome.Failure -> GoogleAccessError.LocalStorage
        is DataOutcome.Success ->
            GoogleAccessError.AnotherAccountRetained.takeIf {
              retained.data.records.isNotEmpty() && retained.data.recordOf(account.subject) == null
            }
      }

  override suspend fun continueAsGuest(): DataOutcome<Unit> =
      edit(DataOperation.ACCOUNT_LINK_SET_GUEST) { it.storeGuest() }

  // A failed native clear must not keep the person linked: the stored link is what the app honors.
  override suspend fun signOut(): DataOutcome<Unit> {
    client.signOut()
    return edit(DataOperation.ACCOUNT_LINK_SET_GUEST) { it.storeGuest() }
  }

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

  private companion object {
    val MODE_KEY = stringPreferencesKey("account_link_mode")
    val SUBJECT_KEY = stringPreferencesKey("account_link_google_subject")
    val EMAIL_KEY = stringPreferencesKey("account_link_google_email")
    val DISPLAY_NAME_KEY = stringPreferencesKey("account_link_google_display_name")
    const val MODE_GUEST = "guest"
    const val MODE_GOOGLE = "google"

    // An unreadable Google record falls back to guest: the local data is guest-owned until a
    // verified link exists, and asking again at every launch would hide that data behind
    // onboarding.
    fun Preferences.toAccountLink(): AccountLink =
        when (this[MODE_KEY]) {
          null -> AccountLink.Undecided
          MODE_GOOGLE -> storedAccount()?.let(AccountLink::Google) ?: AccountLink.Guest
          else -> AccountLink.Guest
        }

    fun Preferences.storedAccount(): GoogleAccount? {
      val subject = this[SUBJECT_KEY]?.takeIf(String::isNotBlank)
      val email = this[EMAIL_KEY]?.takeIf(String::isNotBlank)
      return if (subject == null || email == null) null
      else GoogleAccount(subject, email, this[DISPLAY_NAME_KEY])
    }

    fun MutablePreferences.storeGoogle(account: GoogleAccount) {
      this[MODE_KEY] = MODE_GOOGLE
      this[SUBJECT_KEY] = account.subject
      this[EMAIL_KEY] = account.email
      val displayName = account.displayName
      if (displayName == null) remove(DISPLAY_NAME_KEY) else this[DISPLAY_NAME_KEY] = displayName
    }

    fun MutablePreferences.storeGuest() {
      this[MODE_KEY] = MODE_GUEST
      remove(SUBJECT_KEY)
      remove(EMAIL_KEY)
      remove(DISPLAY_NAME_KEY)
    }
  }
}
