package com.kurobello.tallybook.di

import com.kurobello.tallybook.AppDisplayViewModel
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.CivilToday
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackViewModel
import com.kurobello.tallybook.feature.accounts.viewmodel.AccountsViewModel
import com.kurobello.tallybook.feature.accounts.viewmodel.QuickCuentaViewModel
import com.kurobello.tallybook.feature.budgets.viewmodel.BudgetsViewModel
import com.kurobello.tallybook.feature.categories.viewmodel.CategoriesViewModel
import com.kurobello.tallybook.feature.categories.viewmodel.QuickCategoryViewModel
import com.kurobello.tallybook.feature.driveprobe.viewmodel.DriveProbeViewModel
import com.kurobello.tallybook.feature.history.viewmodel.HistoryDateProvider
import com.kurobello.tallybook.feature.history.viewmodel.HistoryRepositories
import com.kurobello.tallybook.feature.history.viewmodel.HistoryViewModel
import com.kurobello.tallybook.feature.home.HomeRepositories
import com.kurobello.tallybook.feature.home.HomeViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoRepositories
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.ManageMovimientoRepositories
import com.kurobello.tallybook.feature.movimientos.viewmodel.ManageMovimientoViewModel
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileExportDependencies
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileProblemReportDependencies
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
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module

internal val viewModelModule = module {
  viewModel { AppStartupViewModel(bootstrapper = get(), accountLinks = get()) }
  viewModel { DriveProbeViewModel(accountLinks = get(), runner = get()) }
  viewModel { parameters -> OnboardingViewModel(entry = parameters.get(), accountLinks = get()) }
  viewModel {
    AppDisplayViewModel(
        preferencesRepository = get(),
        categoriaRepository = get(),
        categorySeedProvider = get(),
    )
  }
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
                source = get(),
                sharer = get(),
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
        computationDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)),
    )
  }
  viewModel { CategoriesViewModel(categorias = get(), monedaPrincipal = get(), suggester = get()) }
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
    RecentTransferenciasViewModel(transferencias = get(), cuentas = get(), monedaPrincipal = get())
  }
}
