package com.kurobello.tallybook.feature.profile.viewmodel

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.StoreLink
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.hasUserData
import com.kurobello.tallybook.core.data.export.ExportDestination
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.export.MovimientoExporter
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.di.datasetApplication
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseUiState
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseViewModel
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.koin.core.KoinApplication
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.scope.Scope
import org.koin.dsl.module
import org.koin.viewmodel.defaultExtras
import org.koin.viewmodel.resolveViewModel
import org.robolectric.RobolectricTestRunner

private const val WAIT_MS = 10_000L

private class TestOwner : ViewModelStoreOwner {
  override val viewModelStore = ViewModelStore()
}

@OptIn(ExperimentalCoroutinesApi::class, KoinInternalApi::class)
@RunWith(RobolectricTestRunner::class)
internal class ProfileGuestEraseGraphHostTest {
  @Test
  fun `a confirmation erases the file backed guest, clears the link and reopens an empty guest`() =
      withApplication { application ->
        val controller = application.koin.get<ActiveDatasetController>()
        val files = application.koin.get<DatabaseDriverFactory>()
        val retained = application.koin.get<RetainedDatasetRepository>()
        val links = application.koin.get<AccountLinkRepository>()
        runBlocking { links.continueAsGuest() }
        val other = Dataset.Google(DatasetId.random(), "subject-other")
        assertEquals(DataOutcome.Success(Unit), runBlocking { retained.retain(other, false) })
        application.open(other)
        val first = application.open(Dataset.Guest)
        assertIs<DataOutcome.Success<*>>(
            runBlocking { first.scope.get<EtiquetaRepository>().create("tag") }
        )
        assertEquals(DataOutcome.Success(true), runBlocking { first.hasUserData() })
        val owner = TestOwner()
        val profile = owner.profileViewModel(first.scope)
        runBlocking { withTimeout(WAIT_MS) { profile.uiState.first { it.guestErase.isOffered } } }
        val erase = owner.guestEraseViewModel(application)

        erase.onOpenGuestErase()
        erase.onConfirm()

        val second = runBlocking { controller.awaitSessionAfter(first) }
        assertEquals(Dataset.Guest, second.dataset)
        assertEquals(DataOutcome.Success(false), runBlocking { second.hasUserData() })
        assertEquals(DataOutcome.Success(AccountLink.Undecided), runBlocking { links.link.first() })
        assertTrue(files.exists(other), "Another account's database stays on the phone")
        val records = (runBlocking { retained.state.first() } as DataOutcome.Success).data.records
        assertEquals(listOf(other), records.map { it.dataset })
        runBlocking { withTimeout(WAIT_MS) { erase.uiState.first { !it.isErasing } } }
        assertEquals(GuestEraseUiState(), erase.uiState.value)
        owner.viewModelStore.clear()
      }

  @Test
  fun `a Google session is never offered the entry`() = withApplication { application ->
    val google = application.open(Dataset.Google(DatasetId.random(), "subject-a"))
    val owner = TestOwner()

    val vm = owner.profileViewModel(google.scope)

    assertEquals(ProfileGuestErase(), vm.uiState.value.guestErase)
    owner.viewModelStore.clear()
  }

  @Test
  fun `a moved claim held by any record withdraws the entry from the guest session`() =
      withApplication { application ->
        val links = application.koin.get<AccountLinkRepository>()
        runBlocking { links.continueAsGuest() }
        val retained = application.koin.get<RetainedDatasetRepository>()
        val other = Dataset.Google(DatasetId.random(), "subject-other")
        val guest = application.open(Dataset.Guest)
        val owner = TestOwner()
        val profile = owner.profileViewModel(guest.scope)
        runBlocking { withTimeout(WAIT_MS) { profile.uiState.first { it.guestErase.isOffered } } }

        assertEquals(DataOutcome.Success(Unit), runBlocking { retained.retain(other, true) })

        runBlocking { withTimeout(WAIT_MS) { profile.uiState.first { !it.guestErase.isOffered } } }
        owner.viewModelStore.clear()
      }

  private fun ViewModelStoreOwner.guestEraseViewModel(
      application: KoinApplication
  ): GuestEraseViewModel =
      resolveViewModel(
          vmClass = GuestEraseViewModel::class,
          viewModelStore = viewModelStore,
          extras = defaultExtras(this),
          scope = application.koin.scopeRegistry.rootScope,
      )

  private fun ViewModelStoreOwner.profileViewModel(scope: Scope): ProfileViewModel =
      resolveViewModel(
          vmClass = ProfileViewModel::class,
          viewModelStore = viewModelStore,
          extras = defaultExtras(this),
          scope = scope,
      )

  private suspend fun DatasetSession.hasUserData(): DataOutcome<Boolean> =
      scope.get<TallybookDatabase>().hasUserData(Dispatchers.Unconfined)

  private suspend fun ActiveDatasetController.awaitSessionAfter(
      previous: DatasetSession
  ): DatasetSession =
      withTimeout(WAIT_MS) {
        val open = active.first { it is ActiveDataset.Open && it.session.epoch != previous.epoch }
        (open as ActiveDataset.Open).session
      }

  private fun withApplication(block: (KoinApplication) -> Unit) {
    val directory = createTempDirectory("tallybook-profile-guest-erase-")
    Dispatchers.setMain(Dispatchers.Unconfined)
    val application =
        datasetApplication(
            directory,
            overrides =
                listOf(
                    module {
                      single<LocalArtifacts> { FakeLocalArtifacts() }
                      single<MovimientoExporter> {
                        object : MovimientoExporter {
                          override suspend fun export(
                              owner: ExportOwner,
                              fileName: String,
                              csv: String,
                          ) = DataOutcome.Success(ExportDestination.SHARE_SHEET)
                        }
                      }
                      single<AppInfo> { AppInfo { "1.0" } }
                      single<StoreLink> {
                        object : StoreLink {
                          override fun detailsUri(): String? = null
                        }
                      }
                    }
                ),
        )
    try {
      block(application)
    } finally {
      runBlocking { application.koin.get<ActiveDatasetController>().close() }
      application.close()
      directory.toFile().deleteRecursively()
      Dispatchers.resetMain()
    }
  }

  private fun KoinApplication.open(dataset: Dataset): DatasetSession =
      when (val outcome = runBlocking { koin.get<ActiveDatasetController>().open(dataset) }) {
        is DataOutcome.Success -> outcome.data
        is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
      }
}
