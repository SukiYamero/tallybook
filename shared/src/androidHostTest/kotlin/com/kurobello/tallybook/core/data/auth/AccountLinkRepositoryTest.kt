package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

class AccountLinkRepositoryTest {
  private val account = GoogleAccount("subject-A", "a@example.com", null)

  @Test
  fun `a fresh installation has not chosen yet`() = runTest {
    withDeviceStore { store ->
      assertEquals(DataOutcome.Success(AccountLink.Undecided), repository(store).link.first())
    }
  }

  @Test
  fun `a verified Drive grant links the account across a recreated repository`() = runTest {
    withDeviceStore { store ->
      val result = repository(store).connectDrive(account)

      assertEquals(GoogleAccessResult.Success(account), result)
      assertEquals(
          DataOutcome.Success(AccountLink.Google(account)),
          repository(store).link.first(),
      )
    }
  }

  @Test
  fun `a failed verification links nothing`() = runTest {
    withDeviceStore { store ->
      val repository =
          repository(store) { _, _ -> GoogleAccessResult.Failure(GoogleAccessError.Network) }

      assertEquals(
          GoogleAccessResult.Failure(GoogleAccessError.Network),
          repository.connectDrive(account),
      )
      assertEquals(DataOutcome.Success(AccountLink.Undecided), repository.link.first())
    }
  }

  @Test
  fun `signing out clears the account and the native credential state`() = runTest {
    withDeviceStore { store ->
      val client = RecordingClient()
      val repository = repository(store, client = client)
      repository.connectDrive(account)

      repository.signOut()

      assertEquals(1, client.signOuts)
      assertEquals(DataOutcome.Success(AccountLink.Guest), repository.link.first())
    }
  }

  @Test
  fun `an incomplete Google record reads as guest`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("account_link_mode")] = "google" }

      assertEquals(DataOutcome.Success(AccountLink.Guest), repository(store).link.first())
    }
  }

  @Test
  fun `unrelated device writes do not re-emit the link`() = runTest {
    withDeviceStore { store ->
      val emissions = mutableListOf<DataOutcome<AccountLink>>()
      backgroundScope.launch { repository(store).link.collect { emissions += it } }
      advanceUntilIdle()

      store.edit { it[stringPreferencesKey("unrelated_device_key")] = "value" }
      advanceUntilIdle()

      assertEquals(
          listOf<DataOutcome<AccountLink>>(DataOutcome.Success(AccountLink.Undecided)),
          emissions,
      )
    }
  }

  @Test
  fun `the link lives in the device file only`() = runTest {
    val directory = createTempDirectory("tallybook-account-link-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      repository(factory.create(PreferencesFile.DEVICE)).continueAsGuest()

      assertTrue(factory.create(PreferencesFile.APP).data.first().asMap().isEmpty())
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  private fun repository(
      store: DataStore<Preferences>,
      client: GoogleAccessClient = RecordingClient(),
      verifier: DriveAccessVerifier = DriveAccessVerifier { _, _ ->
        GoogleAccessResult.Success(Unit)
      },
  ) = AccountLinkRepositoryImpl(store, client, verifier)

  private suspend fun TestScope.withDeviceStore(block: suspend (DataStore<Preferences>) -> Unit) {
    val directory = createTempDirectory("tallybook-account-link-")
    val factory =
        PreferencesDataStoreFactory(
            DirectoryPathProvider(directory),
            StandardTestDispatcher(testScheduler),
        )
    try {
      block(factory.create(PreferencesFile.DEVICE))
    } finally {
      factory.close()
      directory.toFile().deleteRecursively()
    }
  }

  private class RecordingClient : GoogleAccessClient {
    var signOuts = 0

    override val isAvailable: Boolean = true

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
        GoogleAccessResult.Failure(GoogleAccessError.Unavailable)

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> =
        GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))

    override suspend fun signOut(): GoogleAccessResult<Unit> {
      signOuts++
      return GoogleAccessResult.Success(Unit)
    }

    override suspend fun clearToken(grant: DriveAccessGrant): GoogleAccessResult<Unit> =
        GoogleAccessResult.Success(Unit)
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
