package com.kurobello.tallybook

import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.FakeMonedaPrincipalRepository
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.data.UnsupportedCategoriaRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.auth.AccountLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppStartupViewModelTest {

  @Test
  fun initializesOnceAndExposesReadyAfterBootstrapSucceeds() = runTest {
    val monedas = FakeMonedaPrincipalRepository()
    val viewModel =
        AppStartupViewModel(bootstrapper(monedas), FakeAccountLinkRepository(), backgroundScope)

    runCurrent()

    assertEquals(1, monedas.initializeCalls)
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun exposesFailureUntilRetrySucceeds() = runTest {
    val outcomes =
        listOf(
            DataOutcome.Failure(DataError.Local(IllegalStateException())),
            DataOutcome.Success(Unit),
        )
    val monedas = FakeMonedaPrincipalRepository(onInitialize = { call -> outcomes[call - 1] })
    val viewModel =
        AppStartupViewModel(bootstrapper(monedas), FakeAccountLinkRepository(), backgroundScope)

    runCurrent()
    assertEquals(AppStartupUiState.Error, viewModel.uiState.value)

    viewModel.onRetry()
    runCurrent()

    assertEquals(2, monedas.initializeCalls)
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun ignoresRetryWhileInitializationIsRunning() = runTest {
    val started = CompletableDeferred<Unit>()
    val result = CompletableDeferred<DataOutcome<Unit>>()
    val monedas =
        FakeMonedaPrincipalRepository(
            onInitialize = {
              started.complete(Unit)
              result.await()
            }
        )
    val viewModel =
        AppStartupViewModel(bootstrapper(monedas), FakeAccountLinkRepository(), backgroundScope)

    runCurrent()
    started.await()
    viewModel.onRetry()
    viewModel.onRetry()
    runCurrent()
    result.complete(DataOutcome.Success(Unit))
    runCurrent()

    assertEquals(1, monedas.initializeCalls)
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun firstLaunchShowsOnboardingUntilAChoiceIsRecorded() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val viewModel =
        AppStartupViewModel(
            bootstrapper(FakeMonedaPrincipalRepository()),
            links,
            backgroundScope,
        )

    runCurrent()
    assertEquals(AppStartupUiState.Onboarding, viewModel.uiState.value)

    links.continueAsGuest()
    runCurrent()
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun onboardingIsSkippedWhenGoogleIsUnavailableOrTheLinkIsUnreadable() = runTest {
    val unsupported = FakeAccountLinkRepository(AccountLink.Undecided, googleAvailable = false)
    val unreadable = FakeAccountLinkRepository(AccountLink.Undecided)
    unreadable.state.value = DataOutcome.Failure(DataError.Local(IllegalStateException()))

    val first =
        AppStartupViewModel(
            bootstrapper(FakeMonedaPrincipalRepository()),
            unsupported,
            backgroundScope,
        )
    val second =
        AppStartupViewModel(
            bootstrapper(FakeMonedaPrincipalRepository()),
            unreadable,
            backgroundScope,
        )
    runCurrent()

    assertEquals(AppStartupUiState.Ready, first.uiState.value)
    assertEquals(AppStartupUiState.Ready, second.uiState.value)
  }

  private fun bootstrapper(monedas: MonedaPrincipalRepository) =
      LocalDataBootstrapper(
          monedaPrincipal = monedas,
          initialMoneda = { Moneda.COP },
          removeLegacyMoneda = {},
          categoriaRepository = SuccessfulCategoriaRepository(),
          categorySeedProvider = CategorySeedProvider { "Category" },
          cuentaSeedProvider = CuentaSeedProvider(StartupClock) { "Cash" },
          seedDefaultCuenta = { DataOutcome.Success(Unit) },
          changeClock = TestChangeClock(),
          storedMaxChangeStamp = { DataOutcome.Success(null) },
      )

  private class SuccessfulCategoriaRepository :
      CategoriaRepository by UnsupportedCategoriaRepository {
    override fun observeAll(): Flow<DataOutcome<List<Categoria>>> = emptyFlow()

    override suspend fun getAll(): DataOutcome<List<Categoria>> = DataOutcome.Success(emptyList())

    override suspend fun localizeSeeded(categorias: List<Categoria>): DataOutcome<Unit> =
        DataOutcome.Success(Unit)

    override suspend fun ensureSeeded(categorias: List<Categoria>): DataOutcome<Unit> =
        DataOutcome.Success(Unit)
  }
}

private object StartupClock : Clock {
  override fun now(): Instant = Instant.parse("2026-10-24T09:00:00Z")
}
