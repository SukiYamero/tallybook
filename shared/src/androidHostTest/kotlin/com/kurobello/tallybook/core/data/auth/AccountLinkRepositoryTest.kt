package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.dataset.RetainedState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
  fun `the account that owns the retained dataset links`() = runTest {
    withDeviceStore { store ->
      retained(store).retain(retainedDataset("subject-A"), guestPendingErase = false)

      assertEquals(GoogleAccessResult.Success(account), repository(store).connectDrive(account))
      assertEquals(
          DataOutcome.Success(AccountLink.Google(account)),
          repository(store).link.first(),
      )
    }
  }

  @Test
  fun `another account is rejected before Google is asked and nothing is stored`() = runTest {
    withDeviceStore { store ->
      retained(store).retain(retainedDataset("subject-B"), guestPendingErase = false)
      val client = RecordingClient()
      val repository = repository(store, client = client)

      assertEquals(
          GoogleAccessResult.Failure(GoogleAccessError.AnotherAccountRetained),
          repository.connectDrive(account),
      )

      assertEquals(0, client.authorizations)
      assertEquals(DataOutcome.Success(AccountLink.Undecided), repository.link.first())
      assertEquals(
          setOf("retained_datasets"),
          store.data.first().asMap().keys.map { it.name }.toSet(),
      )
    }
  }

  @Test
  fun `a record read failure rejects the link and stores nothing`() = runTest {
    withDeviceStore { store ->
      val client = RecordingClient()
      val unreadable =
          FailingRetainedDatasets(DataOutcome.Failure(DataError.Local(IllegalStateException())))
      val repository = repository(store, client = client, retained = unreadable)

      assertEquals(
          GoogleAccessResult.Failure(GoogleAccessError.LocalStorage),
          repository.connectDrive(account),
      )

      assertEquals(0, client.authorizations)
      assertEquals(DataOutcome.Success(AccountLink.Undecided), repository.link.first())
      assertNull(store.data.first().asMap().keys.firstOrNull { it.name.startsWith("account_link") })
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
      retained: RetainedDatasetRepository = retained(store),
      verifier: DriveAccessVerifier = DriveAccessVerifier { _, _ ->
        GoogleAccessResult.Success(Unit)
      },
  ) = AccountLinkRepositoryImpl(store, client, verifier, retained)

  private fun retained(store: DataStore<Preferences>) = RetainedDatasetRepositoryImpl(store)

  private fun retainedDataset(subject: String) =
      Dataset.Google(DatasetId.parse("dataset-retained")!!, subject)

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
    var authorizations = 0

    override val isAvailable: Boolean = true

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
        GoogleAccessResult.Failure(GoogleAccessError.Unavailable)

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> {
      authorizations++
      return GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))
    }

    override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
        GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

    override suspend fun invalidate(grant: DriveAccessGrant) = Unit

    override suspend fun signOut(): GoogleAccessResult<Unit> {
      signOuts++
      return GoogleAccessResult.Success(Unit)
    }
  }

  private class FailingRetainedDatasets(outcome: DataOutcome<RetainedState>) :
      RetainedDatasetRepository {
    override val state: Flow<DataOutcome<RetainedState>> = flowOf(outcome)

    override fun record(subject: String): Flow<DataOutcome<RetainedRecord?>> = error("not used")

    override suspend fun retain(
        dataset: Dataset.Google,
        guestPendingErase: Boolean,
    ): DataOutcome<Unit> = error("not used")

    override suspend fun markGuestPendingErase(subject: String): DataOutcome<Unit> =
        error("not used")

    override suspend fun markGuestDiverged(subject: String): DataOutcome<Unit> = error("not used")

    override suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit> =
        error("not used")

    override suspend fun convergeTo(
        from: Dataset.Google,
        to: Dataset.Google,
    ): DataOutcome<Unit> = error("not used")

    override suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit> = error("not used")

    override suspend fun setLastActive(subject: String?): DataOutcome<Unit> = error("not used")

    override suspend fun clear(subject: String): DataOutcome<Unit> = error("not used")
  }

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
