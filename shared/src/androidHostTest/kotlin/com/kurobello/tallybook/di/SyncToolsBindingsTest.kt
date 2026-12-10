package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.CycleContext
import com.kurobello.tallybook.core.data.sync.debug.AccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.DebugCompactionTuning
import com.kurobello.tallybook.core.data.sync.debug.DebugSyncCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.DeviceAccountStoreReset
import com.kurobello.tallybook.core.data.sync.debug.LinkedAccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.LocalReadout
import com.kurobello.tallybook.core.data.sync.debug.LoggingSyncTelemetry
import com.kurobello.tallybook.core.data.sync.debug.PoisonFiles
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugLog
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
    assertEquals(appModules, appModulesFor(developmentToolsEnabled = false))
    assertEquals(appModules + syncDebugModule, appModulesFor(developmentToolsEnabled = true))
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
    withApplication(
        developmentToolsEnabled = true,
        overrides = listOf(module { single<AccountLinkRepository> { links } }),
    ) { application ->
      val main = StandardTestDispatcher()
      Dispatchers.setMain(main)
      try {
        val guest = application.open(Dataset.Guest)
        val screen = guest.scope.get<SyncToolsViewModel>()
        main.scheduler.runCurrent()

        val state = screen.uiState.value
        assertTrue(state.googleLinked)
        assertTrue(state.canWipeAll)
        assertFalse(state.hasGoogleDataset)
        assertFalse(state.canRun)
        assertFalse(state.canRefresh)
      } finally {
        Dispatchers.resetMain()
      }
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `a guest link keeps the whole folder wipe off`() {
    withApplication(
        developmentToolsEnabled = true,
        overrides =
            listOf(module { single<AccountLinkRepository> { FakeAccountLinkRepository() } }),
    ) { application ->
      val main = StandardTestDispatcher()
      Dispatchers.setMain(main)
      try {
        val screen = application.open(Dataset.Guest).scope.get<SyncToolsViewModel>()
        main.scheduler.runCurrent()

        assertFalse(screen.uiState.value.googleLinked)
        assertFalse(screen.uiState.value.canWipeAll)
      } finally {
        Dispatchers.resetMain()
      }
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

private fun KoinApplication.open(dataset: Dataset): DatasetSession =
    when (val outcome = runBlocking { koin.get<ActiveDatasetController>().open(dataset) }) {
      is DataOutcome.Success -> outcome.data
      is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
    }

private fun withApplication(
    developmentToolsEnabled: Boolean,
    overrides: List<Module> = emptyList(),
    block: (KoinApplication) -> Unit,
) {
  val directory = createTempDirectory("tallybook-sync-tools-")
  val application = datasetApplication(directory, developmentToolsEnabled, overrides)
  try {
    block(application)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
  }
}
