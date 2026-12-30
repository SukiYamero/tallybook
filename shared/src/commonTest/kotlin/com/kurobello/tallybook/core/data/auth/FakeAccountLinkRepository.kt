package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeAccountLinkRepository(
    initial: AccountLink = AccountLink.Guest,
    override val googleAvailable: Boolean = true,
) : AccountLinkRepository {
  val state = MutableStateFlow<DataOutcome<AccountLink>>(DataOutcome.Success(initial))
  var signInResult: suspend () -> GoogleAccessResult<GoogleAccount> = {
    GoogleAccessResult.Success(TEST_GOOGLE_ACCOUNT)
  }
  var connectResult: suspend (GoogleAccount) -> GoogleAccessResult<GoogleAccount> = {
    GoogleAccessResult.Success(it)
  }
  var guestFails = false
  var suggested: GoogleAccount? = null
  var suggestionRead: suspend () -> GoogleAccount? = { suggested }
  var signOutResult: suspend () -> DataOutcome<Unit> = { DataOutcome.Success(Unit) }
  var signInCalls = 0
    private set

  val connectedAccounts = mutableListOf<GoogleAccount>()
  var guestCalls = 0
    private set

  override val link: Flow<DataOutcome<AccountLink>> = state

  override suspend fun suggestedAccount(): GoogleAccount? = suggestionRead()

  override suspend fun suggestAccount(account: GoogleAccount): DataOutcome<Unit> {
    suggested = account
    return DataOutcome.Success(Unit)
  }

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> {
    signInCalls++
    return signInResult()
  }

  override suspend fun connectDrive(account: GoogleAccount): GoogleAccessResult<GoogleAccount> {
    connectedAccounts += account
    val result = connectResult(account)
    if (result is GoogleAccessResult.Success) {
      state.value = DataOutcome.Success(AccountLink.Google(result.value))
    }
    return result
  }

  override suspend fun continueAsGuest(suggested: GoogleAccount?): DataOutcome<Unit> {
    guestCalls++
    if (guestFails) return DataOutcome.Failure(DataError.Local(IllegalStateException()))
    this.suggested = suggested
    state.value = DataOutcome.Success(AccountLink.Guest)
    return DataOutcome.Success(Unit)
  }

  var signOutCalls = 0
    private set

  var clearCredentialsCalls = 0
    private set

  var clearCredentialsResult: suspend () -> GoogleAccessResult<Unit> = {
    GoogleAccessResult.Success(Unit)
  }

  override suspend fun clearCredentials(): GoogleAccessResult<Unit> {
    clearCredentialsCalls++
    return clearCredentialsResult()
  }

  override suspend fun signOut(): DataOutcome<Unit> {
    signOutCalls++
    val result = signOutResult()
    if (result is DataOutcome.Success) state.value = DataOutcome.Success(AccountLink.Undecided)
    return result
  }
}

internal val TEST_GOOGLE_ACCOUNT = GoogleAccount("subject-A", "a@example.com", "A")
