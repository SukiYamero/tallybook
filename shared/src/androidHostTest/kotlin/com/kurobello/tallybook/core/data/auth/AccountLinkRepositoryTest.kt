package com.kurobello.tallybook.core.data.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.dataset.ClearAuthority
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okio.IOException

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
  fun `linking an account ends the sign-out an erasure owed, in the same write`() = runTest {
    withDeviceStore { store ->
      repository(store).connectDrive(account)
      store.edit { it[stringPreferencesKey("retained_sign_out_pending")] = account.subject }
      val another = GoogleAccount("subject-B", "b@example.com", null)

      listOf(account, another).forEach { target ->
        store.edit { it[stringPreferencesKey("retained_sign_out_pending")] = account.subject }

        assertEquals(GoogleAccessResult.Success(target), repository(store).connectDrive(target))

        assertEquals(DataOutcome.Success(null), retained(store).signOutPending.first())
        assertEquals(
            DataOutcome.Success(AccountLink.Google(target)),
            repository(store).link.first(),
        )
      }
    }
  }

  @Test
  fun `a failed link keeps the owed sign-out`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("retained_sign_out_pending")] = account.subject }
      val repository =
          repository(store) { _, _ -> GoogleAccessResult.Failure(GoogleAccessError.Network) }

      repository.connectDrive(account)

      assertEquals(DataOutcome.Success(account.subject), retained(store).signOutPending.first())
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
  fun `any account links whatever datasets the phone retains`() = runTest {
    withDeviceStore { store ->
      retained(store).retain(retainedDataset("subject-A"), guestPendingErase = false)
      retained(store).retain(retainedDataset("subject-B", "dataset-other"), false)
      val before = store.data.first().asMap()[stringPreferencesKey("retained_datasets")]
      val another = GoogleAccount("subject-C", "c@example.com", null)

      assertEquals(GoogleAccessResult.Success(another), repository(store).connectDrive(another))
      assertEquals(GoogleAccessResult.Success(account), repository(store).connectDrive(account))

      assertEquals(
          DataOutcome.Success(AccountLink.Google(account)),
          repository(store).link.first(),
      )
      assertEquals(before, store.data.first().asMap()[stringPreferencesKey("retained_datasets")])
    }
  }

  @Test
  fun `linking never reads the retained store`() = runTest {
    withDeviceStore { store ->
      store.edit { it[stringPreferencesKey("retained_datasets")] = "not a document" }

      assertEquals(GoogleAccessResult.Success(account), repository(store).connectDrive(account))

      assertEquals(
          DataOutcome.Success(AccountLink.Google(account)),
          repository(store).link.first(),
      )
    }
  }

  @Test
  fun `another account is refused while the linked account holds a moved claim`() = runTest {
    withDeviceStore { store ->
      val client = RecordingClient()
      val repository = repository(store, client = client)
      repository.connectDrive(account)
      retained(store).retain(retainedDataset(account.subject), guestPendingErase = true)
      val before = store.data.first().asMap()
      val another = GoogleAccount("subject-B", "b@example.com", null)

      assertEquals(
          GoogleAccessResult.Failure(GoogleAccessError.MigrationPending),
          repository.connectDrive(another),
      )

      assertEquals(DataOutcome.Success(AccountLink.Google(account)), repository.link.first())
      assertEquals(before, store.data.first().asMap())
      assertEquals(1, client.authorizations)
    }
  }

  @Test
  fun `the same account reconnects and an unclaimed account switches while a claim is elsewhere`() =
      runTest {
        withDeviceStore { store ->
          val repository = repository(store)
          repository.connectDrive(account)
          retained(store).retain(retainedDataset(account.subject), guestPendingErase = true)

          assertEquals(GoogleAccessResult.Success(account), repository.connectDrive(account))

          retained(store).clearGuestPendingErase(account.subject)
          val another = GoogleAccount("subject-B", "b@example.com", null)
          assertEquals(GoogleAccessResult.Success(another), repository.connectDrive(another))
          assertEquals(DataOutcome.Success(AccountLink.Google(another)), repository.link.first())
        }
      }

  @Test
  fun `a claim held by an account that is not linked does not block a link`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      val another = GoogleAccount("subject-B", "b@example.com", null)
      retained(store).retain(retainedDataset(another.subject), guestPendingErase = true)
      repository.connectDrive(account)

      assertEquals(GoogleAccessResult.Success(another), repository.connectDrive(another))
    }
  }

  @Test
  fun `an unreadable retained store refuses a switch away from the linked account`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.connectDrive(account)
      store.edit { it[stringPreferencesKey("retained_datasets")] = "not a document" }
      val another = GoogleAccount("subject-B", "b@example.com", null)

      assertEquals(
          GoogleAccessResult.Failure(GoogleAccessError.LocalStorage),
          repository.connectDrive(another),
      )
      assertEquals(DataOutcome.Success(AccountLink.Google(account)), repository.link.first())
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
      assertEquals(DataOutcome.Success(AccountLink.Undecided), repository.link.first())
      assertTrue(store.data.first().asMap().keys.none { it.name.startsWith("account_link") })
    }
  }

  @Test
  fun `signing out of a guest link asks again how to continue`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      repository.continueAsGuest()

      repository.signOut()

      assertEquals(DataOutcome.Success(AccountLink.Undecided), repository.link.first())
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
  fun `a guest choice stores the declined account in the same write and never as a link`() =
      runTest {
        withDeviceStore { store ->
          var edits = 0
          val counting =
              object : DataStore<Preferences> by store {
                override suspend fun updateData(
                    transform: suspend (Preferences) -> Preferences
                ): Preferences {
                  edits++
                  return store.updateData(transform)
                }
              }

          repository(counting).continueAsGuest(account)

          assertEquals(1, edits)
          assertEquals(DataOutcome.Success(AccountLink.Guest), repository(store).link.first())
          assertEquals(account, repository(store).suggestedAccount())
        }
      }

  @Test
  fun `the suggestion is dropped once it stops being a pending choice`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      val endings =
          listOf<suspend () -> Unit>(
              { repository.connectDrive(account) },
              { repository.signOut() },
              { repository.continueAsGuest() },
          )

      endings.forEach { ending ->
        repository.suggestAccount(account)

        ending()

        assertNull(repository.suggestedAccount())
      }
    }
  }

  @Test
  fun `an erased account is never suggested again, whoever is linked`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      val subject = account.subject
      listOf(
              ClearAuthority.ErasureCompleted,
              ClearAuthority.ErasureCompletedSilently,
              ClearAuthority.ErasedElsewhere,
          )
          .forEach { authority ->
            val dataset = retainedDataset(subject)
            retained(store).retain(dataset, guestPendingErase = false)
            if (authority == ClearAuthority.ErasedElsewhere) {
              retained(store).markErasedElsewhere(subject, setOf(dataset.id), null)
            }
            repository.suggestAccount(account)

            assertEquals(DataOutcome.Success(Unit), retained(store).clear(subject, authority))

            assertNull(repository.suggestedAccount(), "$authority")
          }
    }
  }

  @Test
  fun `erasing another account or only this phone's copy keeps the suggestion`() = runTest {
    withDeviceStore { store ->
      val repository = repository(store)
      retained(store).retain(retainedDataset(account.subject), guestPendingErase = false)
      retained(store).retain(retainedDataset("subject-B", "dataset-other"), false)
      repository.suggestAccount(account)

      retained(store).clear("subject-B", ClearAuthority.ErasureCompletedSilently)
      retained(store).clear(account.subject, ClearAuthority.LocalErase)

      assertEquals(account, repository.suggestedAccount())
    }
  }

  @Test
  fun `an unreadable suggestion counts as none`() = runTest {
    val unreadable =
        object : DataStore<Preferences> {
          override val data: Flow<Preferences> = flow { throw IOException("disk") }

          override suspend fun updateData(
              transform: suspend (Preferences) -> Preferences
          ): Preferences = throw IOException("disk")
        }

    assertNull(repository(unreadable).suggestedAccount())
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

  private fun retained(store: DataStore<Preferences>) = RetainedDatasetRepositoryImpl(store)

  private fun retainedDataset(subject: String, id: String = "dataset-retained") =
      Dataset.Google(DatasetId.parse(id)!!, subject)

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

  private class DirectoryPathProvider(private val directory: Path) : PreferencesPathProvider {
    override fun path(file: PreferencesFile): String = directory.resolve(file.fileName).toString()
  }
}
