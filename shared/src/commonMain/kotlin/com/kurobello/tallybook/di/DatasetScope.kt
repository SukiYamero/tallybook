package com.kurobello.tallybook.di

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.data.CivilToday
import com.kurobello.tallybook.core.data.dataset.DatasetConvergenceTrigger
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.data.dataset.guestEraseOffered
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackViewModel
import com.kurobello.tallybook.feature.accounts.viewmodel.AccountsViewModel
import com.kurobello.tallybook.feature.accounts.viewmodel.QuickCuentaViewModel
import com.kurobello.tallybook.feature.budgets.viewmodel.BudgetsViewModel
import com.kurobello.tallybook.feature.categories.viewmodel.CategoriesViewModel
import com.kurobello.tallybook.feature.categories.viewmodel.QuickCategoryViewModel
import com.kurobello.tallybook.feature.history.viewmodel.HistoryDateProvider
import com.kurobello.tallybook.feature.history.viewmodel.HistoryRepositories
import com.kurobello.tallybook.feature.history.viewmodel.HistoryViewModel
import com.kurobello.tallybook.feature.home.HomeRepositories
import com.kurobello.tallybook.feature.home.HomeViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoRepositories
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.ManageMovimientoRepositories
import com.kurobello.tallybook.feature.movimientos.viewmodel.ManageMovimientoViewModel
import com.kurobello.tallybook.feature.profile.viewmodel.CoordinatorBackupSource
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileBackupSource
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileExportDependencies
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileProblemReportDependencies
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSignOut
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileViewModel
import com.kurobello.tallybook.feature.recurrentes.viewmodel.RecurrentesRepositories
import com.kurobello.tallybook.feature.recurrentes.viewmodel.RecurrentesViewModel
import com.kurobello.tallybook.feature.search.viewmodel.SearchDateProvider
import com.kurobello.tallybook.feature.search.viewmodel.SearchRepositories
import com.kurobello.tallybook.feature.search.viewmodel.SearchViewModel
import com.kurobello.tallybook.feature.statistics.viewmodel.StatisticsRepositories
import com.kurobello.tallybook.feature.statistics.viewmodel.StatisticsViewModel
import com.kurobello.tallybook.feature.tags.viewmodel.TagsViewModel
import com.kurobello.tallybook.feature.transfers.viewmodel.ManageTransferenciaRepositories
import com.kurobello.tallybook.feature.transfers.viewmodel.ManageTransferenciaViewModel
import com.kurobello.tallybook.feature.transfers.viewmodel.RecentTransferenciasViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.flowOf
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module
import org.koin.dsl.onClose

/**
 * Everything bound to one open dataset, including the shell's ViewModels; the controller creates
 * the scope and declares `Dataset`. Screens resolve them with `koinViewModel(scope =
 * LocalDatasetScope.current)`.
 */
val datasetScopeModule = module {
  scope(datasetScopeQualifier) {
    scoped<SqlDriver> { get<DatabaseDriverFactory>().createDriver(get<Dataset>()) } onClose
        {
          it?.close()
        }
    scoped { TallybookDatabase(get<SqlDriver>()) }

    viewModel {
      HomeViewModel(
          repositories = HomeRepositories(get(), get(), get(), get(), get(), get(), get()),
          today = CivilToday(get(), get()),
      )
    }
    viewModel { parameters ->
      HistoryViewModel(
          repositories = HistoryRepositories(get(), get(), get(), get()),
          savedStateHandle = get(),
          unknownCategoryLabel = parameters.get(),
          dateProvider = HistoryDateProvider(get(), get()),
          computationDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)),
      )
    }
    viewModel {
      AddMovimientoViewModel(
          repositories =
              AddMovimientoRepositories(
                  monedaPrincipal = get(),
                  preferences = get(),
                  categorias = get(),
                  movimientos = get(),
                  etiquetas = get(),
                  cuentas = get(),
                  recurrencias = get(),
                  voice = get(),
                  correcciones = get(),
                  presupuestos = get(),
              ),
          idGenerator = get(),
          clock = get(),
          timeZoneProvider = get(),
          entryEngine = get(),
      )
    }
    viewModel {
      ManagementFeedbackViewModel(
          movimientoRepository = get(),
          transferenciaRepository = get(),
          recurrenciaRepository = get(),
      )
    }
    viewModel { parameters ->
      ManageMovimientoViewModel(
          repositories = ManageMovimientoRepositories(get(), get(), get(), get(), get()),
          clock = get(),
          timeZoneProvider = get(),
          feedback = parameters.get(),
      )
    }
    viewModel { QuickCategoryViewModel(categoriaRepository = get(), suggester = get()) }
    viewModel { parameters ->
      SearchViewModel(
          repositories = SearchRepositories(get(), get(), get(), get(), get()),
          savedStateHandle = get(),
          unknownCategoryLabel = parameters.get(),
          dateProvider = SearchDateProvider(get(), get()),
          computationDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)),
      )
    }
    viewModel {
      StatisticsViewModel(
          repositories =
              StatisticsRepositories(
                  monedaPrincipal = get(),
                  statistics = get(),
                  actividades = get(),
                  categorias = get(),
                  etiquetas = get(),
                  cuentas = get(),
              ),
          savedStateHandle = get(),
          civilToday = CivilToday(get(), get()),
          computationDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)),
      )
    }
    viewModel {
      ProfileViewModel(
          preferencesRepository = get(),
          monedaPrincipal = get(),
          export =
              ProfileExportDependencies(
                  owner = ExportOwner.of(get<Dataset>()),
                  source = get(),
                  exporter = get(),
                  decimalSeparator = get(),
                  clock = get(),
                  timeZoneProvider = get(),
              ),
          problemReport =
              ProfileProblemReportDependencies(
                  repository = get(),
                  today = CivilToday(get(), get()),
                  canSend = get<ErrorReporting>().canSendProblemReport,
                  send = get<ErrorReporting>()::sendProblemReport,
              ),
          appInfo = get(),
          accountLinks = get(),
          signOut =
              get<DatasetTransitions>().let { transitions ->
                ProfileSignOut { transitions.signOut().await() }
              },
          network = get(),
          computationDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)),
          backupSource = backupSourceOrNull(),
          storeLink = get(),
          guestEraseOffered =
              if (get<Dataset>() is Dataset.Guest)
                  get<RetainedDatasetRepository>().guestEraseOffered()
              else flowOf(false),
      )
    }
    viewModel {
      CategoriesViewModel(categorias = get(), monedaPrincipal = get(), suggester = get())
    }
    viewModel { TagsViewModel(etiquetas = get(), monedaPrincipal = get()) }
    viewModel {
      AccountsViewModel(
          cuentas = get(),
          saldos = get(),
          monedaPrincipal = get(),
          today = CivilToday(get(), get()),
      )
    }
    viewModel { QuickCuentaViewModel(cuentaRepository = get()) }
    viewModel {
      BudgetsViewModel(
          presupuestos = get(),
          cuentas = get(),
          categorias = get(),
          monedaPrincipal = get(),
          today = CivilToday(get(), get()),
      )
    }
    viewModel {
      RecurrentesViewModel(
          repositories =
              RecurrentesRepositories(
                  recurrencias = get(),
                  categorias = get(),
                  cuentas = get(),
                  etiquetas = get(),
                  presupuestos = get(),
              ),
          today = CivilToday(get(), get()),
      )
    }
    viewModel { parameters ->
      ManageTransferenciaViewModel(
          repositories =
              ManageTransferenciaRepositories(
                  transferencias = get(),
                  cuentas = get(),
                  monedaPrincipal = get(),
              ),
          idGenerator = get(),
          clock = get(),
          timeZoneProvider = get(),
          feedback = parameters.get(),
      )
    }
    viewModel {
      RecentTransferenciasViewModel(
          transferencias = get(),
          cuentas = get(),
          monedaPrincipal = get(),
      )
    }
  }
}

// The coordinator is declared in every dataset scope, so a guest scope would build an
// idle one.
internal fun Scope.backupSourceOrNull(): ProfileBackupSource? =
    if (syncsToDrive())
        getOrNull<SyncCoordinator>()?.let {
          CoordinatorBackupSource(it, beforeBackUpNow = get<DatasetConvergenceTrigger>()::retryNow)
        }
    else null
