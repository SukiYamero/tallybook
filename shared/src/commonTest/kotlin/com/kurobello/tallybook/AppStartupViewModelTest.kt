package com.kurobello.tallybook

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.data.UnsupportedCategoriaRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.auth.AccountLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppStartupViewModelTest {

  @Test
  fun initializesOnceAndExposesReadyAfterBootstrapSucceeds() = runTest {
    val preferences = FakePreferencesRepository(DataOutcome.Success(Unit))
    val viewModel =
        AppStartupViewModel(bootstrapper(preferences), FakeAccountLinkRepository(), backgroundScope)

    runCurrent()

    assertEquals(1, preferences.initializeCalls)
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun exposesFailureUntilRetrySucceeds() = runTest {
    val preferences =
        FakePreferencesRepository(
            DataOutcome.Failure(DataError.Local(IllegalStateException())),
            DataOutcome.Success(Unit),
        )
    val viewModel =
        AppStartupViewModel(bootstrapper(preferences), FakeAccountLinkRepository(), backgroundScope)

    runCurrent()
    assertEquals(AppStartupUiState.Error, viewModel.uiState.value)

    viewModel.onRetry()
    runCurrent()

    assertEquals(2, preferences.initializeCalls)
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun ignoresRetryWhileInitializationIsRunning() = runTest {
    val preferences = SuspendingPreferencesRepository()
    val viewModel =
        AppStartupViewModel(bootstrapper(preferences), FakeAccountLinkRepository(), backgroundScope)

    runCurrent()
    preferences.started.await()
    viewModel.onRetry()
    viewModel.onRetry()
    runCurrent()
    preferences.result.complete(DataOutcome.Success(Unit))
    runCurrent()

    assertEquals(1, preferences.initializeCalls)
    assertEquals(AppStartupUiState.Ready, viewModel.uiState.value)
  }

  @Test
  fun firstLaunchShowsOnboardingUntilAChoiceIsRecorded() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Undecided)
    val viewModel =
        AppStartupViewModel(
            bootstrapper(FakePreferencesRepository(DataOutcome.Success(Unit))),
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
            bootstrapper(FakePreferencesRepository(DataOutcome.Success(Unit))),
            unsupported,
            backgroundScope,
        )
    val second =
        AppStartupViewModel(
            bootstrapper(FakePreferencesRepository(DataOutcome.Success(Unit))),
            unreadable,
            backgroundScope,
        )
    runCurrent()

    assertEquals(AppStartupUiState.Ready, first.uiState.value)
    assertEquals(AppStartupUiState.Ready, second.uiState.value)
  }

  private fun bootstrapper(preferences: AppPreferencesRepository) =
      LocalDataBootstrapper(
          localeProvider = TestDeviceLocaleProvider,
          preferencesRepository = preferences,
          categoriaRepository = SuccessfulCategoriaRepository(),
          categorySeedProvider = CategorySeedProvider { "Category" },
          cuentaSeedProvider = CuentaSeedProvider(StartupClock) { "Cash" },
          seedDefaultCuenta = { DataOutcome.Success(Unit) },
          changeClock = TestChangeClock(),
          storedMaxChangeStamp = { DataOutcome.Success(null) },
      )

  private open class FakePreferencesRepository(vararg outcomes: DataOutcome<Unit>) :
      AppPreferencesRepository {
    private val results = outcomes.iterator()
    var initializeCalls = 0
      private set

    override val preferences: Flow<DataOutcome<AppPreferencesState>> =
        flowOf(DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(Moneda.COP))))

    override suspend fun initialize(monedaPrincipal: Moneda): DataOutcome<Unit> {
      recordInitialize()
      return results.next()
    }

    protected fun recordInitialize() {
      initializeCalls += 1
    }

    override suspend fun setThemeMode(themeMode: ThemeMode): DataOutcome<Unit> =
        DataOutcome.Success(Unit)

    override suspend fun setErrorReportsEnabled(enabled: Boolean): DataOutcome<Unit> =
        DataOutcome.Success(Unit)

    override suspend fun setAppLocale(appLocale: AppLocale?): DataOutcome<Unit> =
        DataOutcome.Success(Unit)

    override suspend fun setMonedaPrincipal(moneda: Moneda): DataOutcome<Unit> =
        DataOutcome.Success(Unit)
  }

  private class SuspendingPreferencesRepository : FakePreferencesRepository() {
    val started = CompletableDeferred<Unit>()
    val result = CompletableDeferred<DataOutcome<Unit>>()

    override suspend fun initialize(monedaPrincipal: Moneda): DataOutcome<Unit> {
      recordInitialize()
      started.complete(Unit)
      return result.await()
    }
  }

  private class SuccessfulCategoriaRepository :
      CategoriaRepository by UnsupportedCategoriaRepository {
    override fun observeAll(): Flow<DataOutcome<List<Categoria>>> = emptyFlow()

    override suspend fun getAll(): DataOutcome<List<Categoria>> = DataOutcome.Success(emptyList())

    override suspend fun localizeSeeded(categorias: List<Categoria>): DataOutcome<Unit> =
        DataOutcome.Success(Unit)

    override suspend fun ensureSeeded(categorias: List<Categoria>): DataOutcome<Unit> =
        DataOutcome.Success(Unit)
  }

  private data object TestDeviceLocaleProvider : DeviceLocaleProvider {
    override fun currentLanguageTag(): String = "es-CO"
  }
}

private object StartupClock : Clock {
  override fun now(): Instant = Instant.parse("2026-10-24T09:00:00Z")
}
