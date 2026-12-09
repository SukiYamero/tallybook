package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")

private object CredentialNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private object CredentialScope : TransitionScope {
  override fun reportProgress(fraction: Float?) = Unit

  override fun onFailure(cleanup: suspend () -> Unit) = Unit
}

private class CredentialFailures : DataFailureReporter {
  val reported = mutableListOf<Pair<DataOperation, Throwable>>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    reported += operation to cause
  }
}

/**
 * The platform credential clear a silent erase owes: the flag lives in the real retained store, so
 * a "restart" is a new recovery over the same store.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwedCredentialClearTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val a = TEST_GOOGLE_DATASET

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("owed-credential-clear").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `a kill between the silent clear and the credential clear is finished once at the next start`() =
      runTest {
        withDevice { fixture, store ->
          silentlyErased(store)
          assertEquals(DataOutcome.Success(true), repository(store).credentialClearOwed.first())
          assertEquals(0, fixture.links.clearCredentialsCalls)

          recoverOver(fixture, store)

          assertEquals(1, fixture.links.clearCredentialsCalls)
          assertEquals(DataOutcome.Success(false), repository(store).credentialClearOwed.first())

          recoverOver(fixture, store)

          assertEquals(1, fixture.links.clearCredentialsCalls)
        }
      }

  @Test
  fun `a failing clear keeps the flag, reports a fixed message and the next start retries`() =
      runTest {
        withDevice { fixture, store ->
          silentlyErased(store)
          val failures = CredentialFailures()
          fixture.links.clearCredentialsResult = {
            GoogleAccessResult.Failure(GoogleAccessError.Unavailable)
          }

          recoverOver(fixture, store, failures)

          assertEquals(1, fixture.links.clearCredentialsCalls)
          assertEquals(DataOutcome.Success(true), repository(store).credentialClearOwed.first())
          val (operation, cause) = failures.reported.single()
          assertEquals(DataOperation.ACCOUNT_LINK_CLEAR_CREDENTIALS, operation)
          assertEquals("The platform credential clear failed", cause.message)
          assertFalse(cause.message.orEmpty().contains(a.subject))

          fixture.links.clearCredentialsResult = { GoogleAccessResult.Success(Unit) }
          recoverOver(fixture, store, failures)

          assertEquals(2, fixture.links.clearCredentialsCalls)
          assertEquals(DataOutcome.Success(false), repository(store).credentialClearOwed.first())
          assertEquals(1, failures.reported.size)
        }
      }

  @Test
  fun `a clear that throws keeps the flag and never fails the start`() = runTest {
    withDevice { fixture, store ->
      silentlyErased(store)
      val failures = CredentialFailures()
      fixture.links.clearCredentialsResult = { throw IllegalStateException("platform") }

      recoverOver(fixture, store, failures)

      assertEquals(DataOutcome.Success(true), repository(store).credentialClearOwed.first())
      assertEquals(
          listOf(DataOperation.ACCOUNT_LINK_CLEAR_CREDENTIALS),
          failures.reported.map { it.first },
      )
    }
  }

  @Test
  fun `a cancelled clear propagates and keeps the flag`() = runTest {
    withDevice { fixture, store ->
      silentlyErased(store)
      fixture.links.clearCredentialsResult = { throw CancellationException("cancelled") }

      assertFailsWith<CancellationException> { recoverOver(fixture, store) }

      assertEquals(DataOutcome.Success(true), repository(store).credentialClearOwed.first())
    }
  }

  @Test
  fun `without the flag the start makes no credential clear`() = runTest {
    withDevice { fixture, store ->
      recoverOver(fixture, store)

      assertEquals(0, fixture.links.clearCredentialsCalls)
      assertEquals(DataOutcome.Success(false), repository(store).credentialClearOwed.first())
    }
  }

  @Test
  fun `a person who signed in again after the kill is not cleared and the flag is dropped`() =
      runTest {
        withDevice { fixture, store ->
          silentlyErased(store)
          fixture.links.state.value = DataOutcome.Success(AccountLink.Google(ACCOUNT_B))

          recoverOver(fixture, store)

          assertEquals(0, fixture.links.clearCredentialsCalls)
          assertEquals(DataOutcome.Success(false), repository(store).credentialClearOwed.first())
        }
      }

  @Test
  fun `a link that cannot be read keeps the flag and clears nothing`() = runTest {
    withDevice { fixture, store ->
      silentlyErased(store)
      fixture.links.state.value = DataOutcome.Failure(DataError.Local(IOException("link")))

      recoverOver(fixture, store)

      assertEquals(0, fixture.links.clearCredentialsCalls)
      assertEquals(DataOutcome.Success(true), repository(store).credentialClearOwed.first())
    }
  }

  @Test
  fun `only a silent completion owes the credential clear`() = runTest {
    withDevice { _, store ->
      listOf(ClearAuthority.ErasureCompleted, ClearAuthority.LocalErase).forEach { authority ->
        repository(store).retain(a, false)
        if (authority != ClearAuthority.LocalErase) {
          repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
        }

        repository(store).clear(a.subject, authority)

        assertEquals(DataOutcome.Success(false), repository(store).credentialClearOwed.first())
      }
    }
  }

  @Test
  fun `a stored flag that is not a boolean is a failed read, never not owed`() = runTest {
    withDevice { fixture, store ->
      store.edit { it[stringPreferencesKey("retained_credential_clear_owed")] = "yes" }

      assertTrue(repository(store).credentialClearOwed.first() is DataOutcome.Failure)

      recoverOver(fixture, store)

      assertEquals(0, fixture.links.clearCredentialsCalls)
    }
  }

  private suspend fun silentlyErased(store: DataStore<Preferences>) {
    repository(store).retain(a, false)
    repository(store).markGoogleErasePending(a.subject, TEST_ERASE_PLAN)
    assertEquals(
        DataOutcome.Success(Unit),
        repository(store).clear(a.subject, ClearAuthority.ErasureCompletedSilently),
    )
  }

  private fun repository(store: DataStore<Preferences>) = RetainedDatasetRepositoryImpl(store)

  private suspend fun TestScope.recoverOver(
      fixture: TransitionsFixture,
      store: DataStore<Preferences>,
      failures: DataFailureReporter = DataFailureReporter.None,
  ) {
    val retained = RetainedDatasetRepositoryImpl(store, failures)
    val storage =
        AssociationStorage(
            fixture.controller,
            fixture.factory,
            CredentialNode,
            StandardTestDispatcher(testScheduler),
            failures,
        )
    DatasetRecovery(
            retained,
            storage,
            GuestEraser(retained, fixture.controller, storage, failures),
            NoOrphanLedger,
            RecordingOrphanReporter(),
            fixture.links,
            failures,
        )
        .recover(CredentialScope)
  }

  private suspend fun TestScope.withDevice(
      block: suspend (TransitionsFixture, DataStore<Preferences>) -> Unit
  ) {
    val fixture = TransitionsFixture(this, directory)
    fixtures += fixture
    val preferences = Files.createTempDirectory("device-preferences")
    val factory =
        PreferencesDataStoreFactory(
            object : PreferencesPathProvider {
              override fun path(file: PreferencesFile) =
                  preferences.resolve(file.fileName).toString()
            },
            StandardTestDispatcher(testScheduler),
        )
    try {
      block(fixture, factory.create(PreferencesFile.DEVICE))
    } finally {
      factory.close()
      preferences.toFile().deleteRecursively()
    }
  }
}
