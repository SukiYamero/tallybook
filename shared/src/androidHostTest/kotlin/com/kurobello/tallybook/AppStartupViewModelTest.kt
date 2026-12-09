package com.kurobello.tallybook

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.di.datasetScopeModule
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.koin.core.KoinApplication
import org.koin.core.scope.Scope
import org.koin.dsl.koinApplication
import org.koin.dsl.module

@OptIn(ExperimentalCoroutinesApi::class)
class AppStartupViewModelTest {
  private lateinit var directory: File
  private val koinApplications = mutableListOf<KoinApplication>()
  private val factories = mutableListOf<FileDatabaseDriverFactory>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("startup").toFile()
  }

  @AfterTest
  fun tearDown() {
    koinApplications.forEach(KoinApplication::close)
    factories.forEach { factory -> factory.drivers.forEach { it.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `opens the guest dataset once and exposes its session key`() = runTest {
    val fixture = fixture()
    val viewModel = fixture.viewModel(backgroundScope)

    runCurrent()

    assertEquals(1, fixture.bootstraps)
    val open = assertIs<ActiveDataset.Open>(fixture.controller.active.value)
    assertEquals(Dataset.Guest, open.session.dataset)
    assertEquals(AppStartupUiState.Ready(open.session.key), viewModel.uiState.value)
  }

  @Test
  fun `exposes the failure until a retry succeeds`() = runTest {
    val outcomes =
        listOf<DataOutcome<Unit>>(
            DataOutcome.Failure(DataError.Local(IllegalStateException())),
            DataOutcome.Success(Unit),
        )
    val fixture = fixture { call -> outcomes[call - 1] }
    val viewModel = fixture.viewModel(backgroundScope)

    runCurrent()
    assertEquals(AppStartupUiState.Error, viewModel.uiState.value)
    assertEquals(ActiveDataset.None, fixture.controller.active.value)

    viewModel.onRetry()
    runCurrent()

    assertEquals(2, fixture.bootstraps)
    assertIs<AppStartupUiState.Ready>(viewModel.uiState.value)
  }

  @Test
  fun `ignores a retry while opening is running`() = runTest {
    val started = CompletableDeferred<Unit>()
    val result = CompletableDeferred<DataOutcome<Unit>>()
    val fixture = fixture {
      started.complete(Unit)
      result.await()
    }
    val viewModel = fixture.viewModel(backgroundScope)

    runCurrent()
    started.await()
    viewModel.onRetry()
    viewModel.onRetry()
    runCurrent()
    result.complete(DataOutcome.Success(Unit))
    runCurrent()

    assertEquals(1, fixture.bootstraps)
    assertIs<AppStartupUiState.Ready>(viewModel.uiState.value)
  }

  @Test
  fun `first launch shows onboarding until a choice is recorded`() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val fixture = fixture()
    val viewModel = fixture.viewModel(backgroundScope, links)

    runCurrent()
    assertEquals(AppStartupUiState.Onboarding, viewModel.uiState.value)
    assertIs<ActiveDataset.Open>(fixture.controller.active.value)

    links.continueAsGuest()
    runCurrent()
    assertIs<AppStartupUiState.Ready>(viewModel.uiState.value)
  }

  @Test
  fun `onboarding is skipped when Google is unavailable or the link is unreadable`() = runTest {
    val unsupported = FakeAccountLinkRepository(AccountLink.Undecided, googleAvailable = false)
    val unreadable = FakeAccountLinkRepository(AccountLink.Undecided)
    unreadable.state.value = DataOutcome.Failure(DataError.Local(IllegalStateException()))

    val first = fixture().viewModel(backgroundScope, unsupported)
    val second = fixture().viewModel(backgroundScope, unreadable)
    runCurrent()

    assertIs<AppStartupUiState.Ready>(first.uiState.value)
    assertIs<AppStartupUiState.Ready>(second.uiState.value)
  }

  @Test
  fun `a new view model over a live process reuses the open guest session`() = runTest {
    val fixture = fixture()
    fixture.viewModel(backgroundScope)
    runCurrent()
    val session = (fixture.controller.active.value as ActiveDataset.Open).session

    val next = fixture.viewModel(backgroundScope)
    runCurrent()

    assertEquals(1, fixture.bootstraps)
    assertEquals(AppStartupUiState.Ready(session.key), next.uiState.value)
    assertEquals(1, fixture.factory.drivers.size)
  }

  @Test
  fun `two view models starting together share one guest session`() = runTest {
    val fixture = fixture()
    val first = fixture.viewModel(backgroundScope)
    val second = fixture.viewModel(backgroundScope)

    runCurrent()

    val session = (fixture.controller.active.value as ActiveDataset.Open).session
    assertEquals(1, fixture.bootstraps)
    assertEquals(1, fixture.factory.drivers.size)
    assertEquals(AppStartupUiState.Ready(session.key), first.uiState.value)
    assertEquals(AppStartupUiState.Ready(session.key), second.uiState.value)
  }

  @Test
  fun `an epoch bump publishes the new key and a closing session shows loading`() = runTest {
    val fixture = fixture()
    val viewModel = fixture.viewModel(backgroundScope)
    runCurrent()
    val first = (fixture.controller.active.value as ActiveDataset.Open).session

    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
    runCurrent()
    assertEquals(AppStartupUiState.Ready(bumped.key), viewModel.uiState.value)

    fixture.controller.attachShell(bumped.key)
    val closing = launch { fixture.controller.close() }
    runCurrent()
    assertEquals(AppStartupUiState.Initializing, viewModel.uiState.value)
    fixture.controller.releaseShell(bumped.key)
    runCurrent()
    closing.join()
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertNotEquals(first.key, bumped.key)
  }

  private fun TestScope.fixture(
      bootstrap: suspend (call: Int) -> DataOutcome<Unit> = { DataOutcome.Success(Unit) }
  ): Fixture = Fixture(StandardTestDispatcher(testScheduler), bootstrap)

  private inner class Fixture(
      dispatcher: CoroutineDispatcher,
      private val bootstrap: suspend (call: Int) -> DataOutcome<Unit>,
  ) {
    val factory = FileDatabaseDriverFactory(directory).also(factories::add)
    var bootstraps = 0
      private set

    private val application =
        koinApplication {
              modules(module { single<DatabaseDriverFactory> { factory } }, datasetScopeModule)
            }
            .also(koinApplications::add)

    val controller =
        ActiveDatasetController(application.koin, dispatcher) { scope: Scope ->
          scope.get<TallybookDatabase>()
          bootstrap(++bootstraps)
        }

    fun viewModel(
        scope: CoroutineScope,
        links: FakeAccountLinkRepository = FakeAccountLinkRepository(),
    ) = AppStartupViewModel(controller, links, scope)
  }
}
