package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.CycleContext
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.debug.AccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.DebugCompactionTuning
import com.kurobello.tallybook.core.data.sync.debug.DebugSyncCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.DeviceAccountStoreReset
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.LinkedAccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.LocalReadout
import com.kurobello.tallybook.core.data.sync.debug.LoggingSyncTelemetry
import com.kurobello.tallybook.core.data.sync.debug.PoisonFiles
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugLog
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.devtools.TallybookDevelopmentTools
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsViewModel
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class SyncToolsBindingsTest {

  @Test
  fun `a release build binds the no-op checkpoints and the production tuning`() =
      withApplication(developmentToolsEnabled = false) { application ->
        val koin = application.koin
        assertSame(SyncCheckpoints.None, koin.get<SyncCheckpoints>())
        assertSame(CompactionTuning.Default, koin.get<CompactionTuning>())
        assertFalse(koin.get<SyncTelemetry>() is LoggingSyncTelemetry)
      }

  @Test
  fun `a release build has no debug binding at all`() =
      withApplication(developmentToolsEnabled = false) { application ->
        val koin = application.koin
        assertNull(koin.getOrNull<SyncDebugControls>())
        assertNull(koin.getOrNull<SyncDebugLog>())
        assertNull(koin.getOrNull<AccountDriveTools>())

        val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

        assertSame(SyncCheckpoints.None, session.scope.get<CycleContext>().checkpoints)
        assertNull(session.scope.getOrNull<SyncToolsViewModel>())
        assertNull(session.scope.getOrNull<PoisonFiles>())
        assertNull(session.scope.getOrNull<LocalReadout>())
        assertNull(koin.getOrNull<PoisonFiles>())
      }

  @Test
  fun `the release module list is the app module list`() {
    assertEquals(appModules, appModulesFor(developmentTools = null))
    assertEquals(appModules + syncDebugModule, appModulesFor(TallybookDevelopmentTools))
  }

  @Test
  fun `a debug build replaces the seams with the debug ones`() =
      withApplication(developmentToolsEnabled = true) { application ->
        val koin = application.koin
        val checkpoints = koin.get<SyncCheckpoints>()
        assertIs<DebugSyncCheckpoints>(checkpoints)
        assertIs<DebugCompactionTuning>(koin.get<CompactionTuning>())
        assertIs<LoggingSyncTelemetry>(koin.get<SyncTelemetry>())
        assertNotNull(koin.getOrNull<SyncDebugControls>())
        assertIs<LinkedAccountDriveTools>(koin.get<AccountDriveTools>())

        val session = application.open(Dataset.Google(DatasetId.random(), "subject-1"))

        assertSame(checkpoints, session.scope.get<CycleContext>().checkpoints)
        assertNotNull(session.scope.getOrNull<PoisonFiles>())
        assertNotNull(session.scope.getOrNull<LocalReadout>())
      }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `the screen knows whether a Google dataset is open`() =
      withApplication(developmentToolsEnabled = true) { application ->
        Dispatchers.setMain(StandardTestDispatcher())
        try {
          val guest = application.open(Dataset.Guest)
          assertFalse(guest.scope.get<SyncToolsViewModel>().uiState.value.hasGoogleDataset)

          val google = application.open(Dataset.Google(DatasetId.random(), "subject-1"))
          assertTrue(google.scope.get<SyncToolsViewModel>().uiState.value.hasGoogleDataset)
        } finally {
          Dispatchers.resetMain()
        }
      }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `a Google link with only the guest open enables the whole folder wipe and no dataset action`() {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val main = StandardTestDispatcher()
    withApplication(
        developmentToolsEnabled = true,
        overrides = listOf(module { single<AccountLinkRepository> { links } }),
        main = main,
    ) { application ->
      val screen = application.open(Dataset.Guest).scope.get<SyncToolsViewModel>()
      // The owed sign-out comes from a real data store, which answers off the test dispatcher.
      runBlocking {
        withTimeout(5.seconds) {
          while (!screen.uiState.value.googleLinked) {
            main.scheduler.runCurrent()
            delay(10)
          }
        }
      }

      val state = screen.uiState.value
      assertTrue(state.googleLinked)
      assertTrue(state.canWipeAll)
      assertFalse(state.hasGoogleDataset)
      assertFalse(state.canRun)
      assertFalse(state.canRefresh)
    }
  }

  @Test
  fun `the whole folder wipe resolves its Drive bindings from the debug graph`() {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val remote = UnusedRemote()
    withApplication(
        developmentToolsEnabled = true,
        overrides =
            listOf(
                module {
                  single<AccountLinkRepository> { links }
                  single<SyncRemote> { remote }
                }
            ),
    ) { application ->
      val tools = application.koin.get<AccountDriveTools>()

      // The unsupported access client yields no token, so the call stops before any remote call;
      // a binding the lambda needs and the graph lacks would throw here instead.
      val result = runBlocking { tools.wipeEveryFile(TEST_GOOGLE_ACCOUNT.subject) }

      assertIs<DriveWipe.Failed>(result.deletion)
      assertEquals(0, remote.calls)
    }
  }

  @Test
  fun `a guest link has no subject for the whole folder wipe`() {
    withApplication(
        developmentToolsEnabled = true,
        overrides =
            listOf(module { single<AccountLinkRepository> { FakeAccountLinkRepository() } }),
    ) { application ->
      val subject = runBlocking { application.koin.get<AccountDriveTools>().googleSubject.first() }

      assertNull(subject)
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `the account store reset exists only in a debug build`() {
    withApplication(developmentToolsEnabled = false) { application ->
      assertNull(application.koin.getOrNull<DeviceAccountStoreReset>())
    }
    withApplication(developmentToolsEnabled = true) { application ->
      Dispatchers.setMain(StandardTestDispatcher())
      try {
        assertNotNull(application.koin.getOrNull<DeviceAccountStoreReset>())
        val guest = application.open(Dataset.Guest)
        assertTrue(guest.scope.get<SyncToolsViewModel>().uiState.value.canResetAccountStore)
      } finally {
        Dispatchers.resetMain()
      }
    }
  }

  @Test
  fun `a release build has no account store reset and its erasure steps never hold`() =
      withApplication(developmentToolsEnabled = false) { application ->
        val koin = application.koin
        assertNull(koin.getOrNull<DeviceAccountStoreReset>())
        assertNull(koin.getOrNull<SyncDebugControls>())
        val checkpoints = koin.get<SyncCheckpoints>()
        assertSame(SyncCheckpoints.None, checkpoints)

        // Without controls nothing can arm a hold, and the production checkpoints return at once.
        ErasureSteps.All.forEach { step ->
          runBlocking {
            withTimeout(1.seconds) { checkpoints.reached(ErasureSteps.checkpoint(step)) }
          }
        }

        listOf(Dataset.Guest, Dataset.Google(DatasetId.random(), "subject-1")).forEach {
          val session = application.open(it)
          assertNull(session.scope.getOrNull<SyncToolsViewModel>(), "$it")
        }
      }

  @Test
  fun `a later module overrides an earlier binding without extra configuration`() {
    val application = koinApplication {
      modules(module { single<String> { "release" } }, module { single<String> { "debug" } })
    }

    assertEquals("debug", application.koin.get<String>())
    application.close()
  }
}

private class UnusedRemote : SyncRemote {
  var calls = 0

  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> = unused()

  override suspend fun generateIds(
      grant: DriveAccessGrant,
      count: Int,
  ): GoogleApiResult<List<String>> = unused()

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized> = unused()

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> = unused()

  override suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?> =
      unused()

  override suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray> = unused()

  override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> = unused()

  private fun <T> unused(): GoogleApiResult<T> {
    calls++
    return GoogleApiResult.Failure(GoogleApiError.Network)
  }
}

private fun KoinApplication.open(dataset: Dataset): DatasetSession =
    when (val outcome = runBlocking { koin.get<ActiveDatasetController>().open(dataset) }) {
      is DataOutcome.Success -> outcome.data
      is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
    }

/**
 * A [main] dispatcher stays installed until the data stores close: a screen that collected from
 * them is cancelled by that close, and cancelling needs a Main dispatcher.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private fun withApplication(
    developmentToolsEnabled: Boolean,
    overrides: List<Module> = emptyList(),
    main: TestDispatcher? = null,
    block: (KoinApplication) -> Unit,
) {
  val directory = createTempDirectory("tallybook-sync-tools-")
  val application = datasetApplication(directory, developmentToolsEnabled, overrides)
  main?.let(Dispatchers::setMain)
  try {
    block(application)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
    if (main != null) Dispatchers.resetMain()
  }
}
