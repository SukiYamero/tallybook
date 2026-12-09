package com.kurobello.tallybook.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDocument
import com.kurobello.tallybook.core.data.dataset.RetainedState
import com.kurobello.tallybook.core.data.dataset.SessionForegroundRelay
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingUiState
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.parameter.parametersOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

private val ACCOUNT_A = GoogleAccount("subject-A", "a@example.com", "A")
private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")
private val DATASET_B = Dataset.Google(DatasetId.parse("dataset-local-b")!!, ACCOUNT_B.subject)
private val DATASET_A = Dataset.Google(DatasetId.parse("dataset-local-a")!!, ACCOUNT_A.subject)

/**
 * The welcome screen of the window an erasure's failed sign-out leaves, over the whole app on real
 * files and stores: the link is still account A's and A's data is gone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwedSignOutWelcomeTest {
  @BeforeTest
  fun setMain() {
    // The ViewModels of the app build their scope on Dispatchers.Main.
    Dispatchers.setMain(Dispatchers.Unconfined)
  }

  @AfterTest
  fun resetMain() {
    Dispatchers.resetMain()
  }

  @Test
  fun `signing in as A again clears the flag and offers the association, with no sign-out`() =
      withDirectory { directory ->
        prepareWindow(directory)

        boot(directory) { koin, google ->
          assertWelcome(koin)

          signIn(koin, google, ACCOUNT_A)

          awaitSelection(koin, StartupSelection.OpenGuest(offerAssociation = true))
          awaitStartup(koin) { it is AppStartupUiState.Ready }
          assertNull(owed(koin))
          assertEquals(0, google.signOuts)
        }

        // A later start finds the new link and must not sign it out.
        boot(directory) { koin, google ->
          awaitSelection(koin, StartupSelection.OpenGuest(offerAssociation = true))

          assertEquals(
              DataOutcome.Success(AccountLink.Google(ACCOUNT_A)),
              runBlocking { koin.get<AccountLinkRepository>().link.first() },
          )
          assertEquals(0, google.signOuts)
        }
      }

  @Test
  fun `signing in as B opens B's dataset and leaves A erased`() = withDirectory { directory ->
    prepareWindow(directory)

    boot(directory) { koin, google ->
      assertWelcome(koin)

      signIn(koin, google, ACCOUNT_B)

      awaitOpen(koin, DATASET_B)
      assertNull(owed(koin))
      assertEquals(
          listOf(DATASET_B),
          records(koin).map { it.dataset },
      )
      assertFalse(koin.get<DatabaseDriverFactory>().exists(DATASET_A))
      assertEquals(0, google.signOuts)
      assertEquals(
          DataOutcome.Success(AccountLink.Google(ACCOUNT_B)),
          runBlocking { koin.get<AccountLinkRepository>().link.first() },
      )
    }
  }

  private fun assertWelcome(koin: Koin) {
    owedSignOut(koin)
    awaitSelection(koin, StartupSelection.OpenGuest(offerAssociation = false))
    exerciseForeground(koin)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        koin.get<DatasetTransitions>().state.value,
    )
    awaitStartup(koin) { it == AppStartupUiState.Onboarding }
  }

  private fun awaitStartup(koin: Koin, expected: (AppStartupUiState) -> Boolean) {
    val startup: AppStartupViewModel = koin.get()
    runBlocking { withTimeout(WAIT_MS) { startup.uiState.first(expected) } }
  }

  private fun owed(koin: Koin): String? = runBlocking {
    (koin.get<RetainedDatasetRepository>().signOutPending.first() as DataOutcome.Success).data
  }

  private fun records(koin: Koin) = runBlocking {
    (koin.get<RetainedDatasetRepository>().state.first() as DataOutcome.Success<RetainedState>)
        .data
        .records
  }

  /** Welcome, then Google with [account] and Drive allowed, the way the person taps through. */
  private fun signIn(koin: Koin, google: ScriptedGoogle, account: GoogleAccount) {
    google.nextAccount = account
    val onboarding: OnboardingViewModel = koin.get { parametersOf(OnboardingEntry.FirstLaunch) }
    onboarding.onContinueWithGoogle()
    runBlocking {
      withTimeout(WAIT_MS) { onboarding.uiState.first { it is OnboardingUiState.DriveAccess } }
    }
    onboarding.onAllowDrive()
    runBlocking {
      withTimeout(WAIT_MS) {
        // Polled: two separate store reads never settle in one emission.
        while (
            koin.get<AccountLinkRepository>().link.first() !=
                DataOutcome.Success(AccountLink.Google(account)) ||
                koin.get<RetainedDatasetRepository>().signOutPending.first() !=
                    DataOutcome.Success(null)
        ) {
          delay(POLL_MS)
        }
      }
    }
  }

  /** A is linked and has no record; B's dataset is retained. */
  private fun prepareWindow(directory: Path) {
    val application = application(directory, ScriptedGoogle())
    try {
      runBlocking {
        val controller = application.koin.get<ActiveDatasetController>()
        controller.open(DATASET_B)
        controller.close()
        application.koin.get<RetainedDatasetRepository>().retain(DATASET_B, false)
        application.koin.get<AccountLinkRepository>().connectDrive(ACCOUNT_A)
      }
    } finally {
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
    }
  }

  /**
   * What an erasure's clear leaves when its sign-out fails: the flag, written while the app runs. A
   * restart would finish the sign-out, since the real link clears itself even when the platform
   * call fails.
   */
  private fun owedSignOut(koin: Koin) {
    awaitSelection(koin, StartupSelection.OpenGuest(offerAssociation = true))
    runBlocking {
      koin.get<DataStore<Preferences>>(named(PreferencesFile.DEVICE)).edit {
        it[RetainedDocument.SIGN_OUT_PENDING_KEY] = ACCOUNT_A.subject
      }
    }
  }

  private fun awaitSelection(koin: Koin, expected: StartupSelection) {
    runBlocking {
      withTimeout(WAIT_MS) {
        koin.get<DatasetTransitions>().state.first { it == TransitionState.Idle(expected) }
      }
    }
  }

  private fun awaitOpen(koin: Koin, expected: Dataset) {
    runBlocking {
      withTimeout(WAIT_MS) {
        koin.get<ActiveDatasetController>().active.first {
          (it as? ActiveDataset.Open)?.session?.dataset == expected
        }
      }
    }
  }

  private fun exerciseForeground(koin: Koin) {
    koin.get<AppForeground>().set(true)
    runBlocking { delay(SETTLE_MS) }
  }

  private fun boot(directory: Path, block: (Koin, ScriptedGoogle) -> Unit) {
    val google = ScriptedGoogle()
    val application = application(directory, google)
    try {
      application.koin.get<AppForeground>().set(true)
      application.koin.get<SessionForegroundRelay>().start()
      application.koin.get<DatasetTransitions>().start()
      block(application.koin, google)
    } finally {
      runBlocking { application.koin.get<ActiveDatasetController>().close() }
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
    }
  }

  private fun application(directory: Path, google: ScriptedGoogle): KoinApplication =
      datasetApplication(
          directory,
          overrides =
              listOf(
                  module {
                    single<GoogleAccessClient> { google }
                    single<DriveAccessVerifier> { DriveAccessVerifier { _, _ -> verified } }
                    single<SyncRemote> { StartupFailingRemote(StartupCallLog()) }
                    single<NetworkMonitor> {
                      object : NetworkMonitor {
                        override val available = MutableStateFlow(true)
                      }
                    }
                  }
              ),
      )

  private fun withDirectory(block: (Path) -> Unit) {
    val directory = createTempDirectory("tallybook-owed-sign-out-")
    try {
      block(directory)
    } finally {
      directory.toFile().deleteRecursively()
    }
  }

  private companion object {
    const val SETTLE_MS = 300L
    const val POLL_MS = 50L
    const val WAIT_MS = 10_000L
    val verified = GoogleAccessResult.Success(Unit)
  }
}

/** A Google client that signs in as [nextAccount] and never has a Drive token to give. */
private class ScriptedGoogle : GoogleAccessClient {
  var nextAccount: GoogleAccount = ACCOUNT_A
  var signOuts = 0
    private set

  override val isAvailable: Boolean = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
      GoogleAccessResult.Success(nextAccount)

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> =
      GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

  override suspend fun invalidate(grant: DriveAccessGrant) = Unit

  override suspend fun signOut(): GoogleAccessResult<Unit> {
    signOuts++
    return GoogleAccessResult.Success(Unit)
  }
}
