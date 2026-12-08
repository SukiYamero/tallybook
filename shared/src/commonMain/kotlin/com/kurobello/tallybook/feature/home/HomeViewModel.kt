package com.kurobello.tallybook.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CivilToday
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.PresupuestoRepository
import com.kurobello.tallybook.core.data.RecurrenciaRepository
import com.kurobello.tallybook.core.data.SaldoRepository
import com.kurobello.tallybook.core.data.StatisticsRepository
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.BudgetState
import com.kurobello.tallybook.core.model.BudgetStatus
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoDateRange
import com.kurobello.tallybook.core.model.MovimientoPeriodRanges
import com.kurobello.tallybook.core.model.MovimientoSummary
import com.kurobello.tallybook.core.model.StatisticsScope
import com.kurobello.tallybook.core.model.StatisticsSnapshot
import com.kurobello.tallybook.core.model.statisticsRequest
import com.kurobello.tallybook.core.ui.state.failed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.yearMonth

internal data class HomeRepositories(
    val preferences: AppPreferencesRepository,
    val movimientos: MovimientoRepository,
    val categorias: CategoriaRepository,
    val saldos: SaldoRepository,
    val statistics: StatisticsRepository,
    val recurrencias: RecurrenciaRepository,
    val presupuestos: PresupuestoRepository,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class HomeViewModel(
    private val repositories: HomeRepositories,
    private val today: CivilToday,
    scope: CoroutineScope? = null,
) : ViewModel() {

  private val retryRequests = MutableStateFlow(0L)
  private var observationEpoch = 0L
  val uiState: StateFlow<HomeUiState>
    field = MutableStateFlow(HomeUiState.loading())

  private val producer =
      (scope ?: viewModelScope).launch(start = CoroutineStart.UNDISPATCHED) {
        SharingStarted.WhileSubscribed(HOME_STOP_TIMEOUT_MILLIS)
            .command(uiState.subscriptionCount)
            .onEach {
              observationEpoch += 1
              uiState.update { it.revalidating() }
            }
            .collectLatest { command ->
              if (command == SharingCommand.START) {
                val epoch = observationEpoch
                retryRequests
                    .flatMapLatest { revision -> observeHomeState().map { revision to it } }
                    .collect { (revision, state) ->
                      uiState.update { current ->
                        when {
                          epoch != observationEpoch || revision != retryRequests.value -> current
                          state.error != null &&
                              current.hasSnapshot &&
                              state.moneda == current.moneda ->
                              current.copy(
                                  content = current.content.failed(requireNotNull(state.error))
                              )
                          state.isLoading && state.moneda == current.moneda ->
                              current.revalidating()
                          else -> state
                        }
                      }
                    }
              }
            }
      }

  fun retry() {
    retryRequests.update { it + 1 }
    uiState.update { it.revalidating() }
  }

  fun onResume() = retry()

  override fun onCleared() {
    producer.cancel()
  }

  private fun observeHomeState(): Flow<HomeUiState> =
      repositories.preferences.preferences.flatMapLatest { it.toHomeStateFlow() }

  private fun DataOutcome<AppPreferencesState>.toHomeStateFlow(): Flow<HomeUiState> =
      when (this) {
        is DataOutcome.Failure -> HomeUiState.error(error, uiState.value.moneda).asFlow()
        is DataOutcome.Success ->
            when (data) {
              AppPreferencesState.Uninitialized ->
                  HomeUiState.error(
                          DataError.InvalidInput("Preferences are uninitialized after app startup"),
                          uiState.value.moneda,
                      )
                      .asFlow()
              is AppPreferencesState.Ready -> observePersistedHome(data.value.monedaPrincipal)
            }
      }

  // Every resume resubscribes, so the month and the day are read again then and roll over like
  // History.
  private fun observePersistedHome(moneda: Moneda): Flow<HomeUiState> {
    val date = today.date()
    val month = MovimientoPeriodRanges.calendarMonth(date.yearMonth)
    val statistics = statisticsRequest(StatisticsScope.Month, date, moneda, date)
    val extras =
        combine(
            repositories.statistics.observe(statistics).toLoadState(),
            repositories.recurrencias.observePendingCount(date).toLoadState(),
            repositories.presupuestos.observeStatuses(date).toLoadState(),
            ::HomeExtras,
        )
    val summaries =
        combine(
            repositories.movimientos.observeSummary(moneda, month).toLoadState(),
            repositories.movimientos
                .observeSummary(moneda, MovimientoDateRange(date, date))
                .toLoadState(),
            ::HomeSummaries,
        )
    return combine(
        summaries,
        repositories.movimientos.observeRecent(moneda, HOME_RECENT_LIMIT).toLoadState(),
        repositories.categorias.observeAll().toLoadState(),
        repositories.saldos.observeTotales().toLoadState(),
        extras,
    ) { summary, recent, categorias, totales, extra ->
      HomeSnapshot.from(summary, recent, categorias, totales, extra, moneda, date).toUiState(moneda)
    }
  }
}

private sealed interface LoadState<out T> {
  data object Loading : LoadState<Nothing>

  data class Value<T>(val outcome: DataOutcome<T>) : LoadState<T>
}

private fun <T> Flow<DataOutcome<T>>.toLoadState(): Flow<LoadState<T>> =
    map<DataOutcome<T>, LoadState<T>> { LoadState.Value(it) }.onStart { emit(LoadState.Loading) }

private fun HomeUiState.asFlow(): Flow<HomeUiState> = kotlinx.coroutines.flow.flowOf(this)

/**
 * Both periods come from the same query, so a failure in either one is a Home error rather than a
 * hidden part: showing one without the other could contradict it.
 */
private class HomeSummaries(
    val month: LoadState<MovimientoSummary>,
    val today: LoadState<MovimientoSummary>,
) {
  val error: DataError?
    get() = month.errorOrNull() ?: today.errorOrNull()

  val isLoading: Boolean
    get() = month is LoadState.Loading || today is LoadState.Loading
}

/** Reads whose failure only hides their own part of Home. */
private class HomeExtras(
    val statistics: LoadState<StatisticsSnapshot>,
    val pendingRecurrentes: LoadState<Int>,
    val budgets: LoadState<List<BudgetStatus>>,
)

private data class HomeSnapshot(
    val summary: MovimientoSummary?,
    val todayGastos: Money?,
    val recent: List<Movimiento>?,
    val categoriasById: Map<String, Categoria>?,
    val totalBalance: Money?,
    val statistics: HomeStatistics?,
    val pendingRecurrentes: Int,
    val budgetsToReview: Int,
    val error: DataError?,
    val isLoading: Boolean,
) {
  fun toUiState(moneda: Moneda): HomeUiState =
      when {
        error != null -> HomeUiState.error(error, moneda)
        isLoading -> HomeUiState.loading(moneda)
        else ->
            HomeUiState.ready(
                HomeContent(
                    summary = requireNotNull(summary),
                    todayGastos = requireNotNull(todayGastos),
                    recent = requireNotNull(recent),
                    categoriasById = requireNotNull(categoriasById),
                    totalBalance = requireNotNull(totalBalance),
                    statistics = statistics,
                    pendingRecurrentes = pendingRecurrentes,
                    budgetsToReview = budgetsToReview,
                )
            )
      }

  companion object {
    /** A failed [HomeExtras] read only hides its card or row, so it is never a Home error. */
    @Suppress("LongParameterList")
    fun from(
        summaries: HomeSummaries,
        recent: LoadState<List<Movimiento>>,
        categorias: LoadState<List<Categoria>>,
        totales: LoadState<Map<Moneda, Money>>,
        extras: HomeExtras,
        moneda: Moneda,
        today: LocalDate,
    ): HomeSnapshot =
        HomeSnapshot(
            summary = summaries.month.successOrNull(),
            todayGastos = summaries.today.successOrNull()?.gastos,
            recent = recent.successOrNull(),
            categoriasById = categorias.successOrNull()?.associateBy { it.id },
            totalBalance = totales.successOrNull()?.let { it[moneda] ?: Money(0, moneda) },
            statistics = extras.statistics.successOrNull()?.homeStatisticsOrNull(today),
            pendingRecurrentes = extras.pendingRecurrentes.successOrNull() ?: 0,
            budgetsToReview =
                extras.budgets.successOrNull().orEmpty().count { it.state != BudgetState.FINE },
            error =
                summaries.error
                    ?: recent.errorOrNull()
                    ?: categorias.errorOrNull()
                    ?: totales.errorOrNull(),
            isLoading =
                summaries.isLoading ||
                    recent is LoadState.Loading ||
                    categorias is LoadState.Loading ||
                    totales is LoadState.Loading ||
                    extras.statistics is LoadState.Loading ||
                    extras.pendingRecurrentes is LoadState.Loading ||
                    extras.budgets is LoadState.Loading,
        )
  }
}

// A total past the Long range hides the card the same way a failed read does.
private fun StatisticsSnapshot.homeStatisticsOrNull(today: LocalDate): HomeStatistics? =
    try {
      toHomeStatistics(today)
    } catch (_: ArithmeticException) {
      null
    }

private fun <T> LoadState<T>.successOrNull(): T? =
    (this as? LoadState.Value)?.outcome.let { it as? DataOutcome.Success }?.data

private fun <T> LoadState<T>.errorOrNull(): DataError? =
    (this as? LoadState.Value)?.outcome.let { it as? DataOutcome.Failure }?.error

private const val HOME_RECENT_LIMIT = 6

private const val HOME_STOP_TIMEOUT_MILLIS = 5_000L

internal fun HomeUiState.revalidating(): HomeUiState = copy(content = content.refreshing())
