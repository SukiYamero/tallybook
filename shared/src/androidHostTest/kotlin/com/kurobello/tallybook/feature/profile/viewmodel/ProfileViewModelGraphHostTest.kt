package com.kurobello.tallybook.feature.profile.viewmodel

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.AppPreferencesRepositoryImpl
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.FakeCuentaRepository
import com.kurobello.tallybook.core.data.FakeEtiquetaRepository
import com.kurobello.tallybook.core.data.FakeTransferenciaRepository
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.MonedaPrincipalRepositoryImpl
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.ProblemReportRepository
import com.kurobello.tallybook.core.data.ProblemReportRepositoryImpl
import com.kurobello.tallybook.core.data.StoreLink
import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.data.TimeZoneProvider
import com.kurobello.tallybook.core.data.TransferenciaRepository
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.FakeRetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.StartupSources
import com.kurobello.tallybook.core.data.dataset.UpdateRequiredLedger
import com.kurobello.tallybook.core.data.export.DeviceDecimalSeparatorProvider
import com.kurobello.tallybook.core.data.export.ExportDestination
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.MovimientoCsvLabels
import com.kurobello.tallybook.core.data.export.MovimientoExportSource
import com.kurobello.tallybook.core.data.export.MovimientoExporter
import com.kurobello.tallybook.core.data.export.RepositoryExportSource
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.reporting.ErrorReportSink
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.di.DispatcherQualifier
import com.kurobello.tallybook.di.datasetScopeModule
import com.kurobello.tallybook.di.testDatasetScope
import com.kurobello.tallybook.di.viewModelModule
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.TimeZone
import org.junit.runner.RunWith
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.viewmodel.defaultExtras
import org.koin.viewmodel.resolveViewModel
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class, KoinInternalApi::class)
@RunWith(RobolectricTestRunner::class)
internal class ProfileViewModelGraphHostTest {
  @Test
  fun `production graph persists currency theme and language`() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    val directory = createTempDirectory("tallybook-profile-vm-")
    val factory =
        PreferencesDataStoreFactory(
            object : PreferencesPathProvider {
              override fun path(file: PreferencesFile) = directory.resolve(file.fileName).toString()
            },
            dispatcher,
        )
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    TallybookDatabase.Schema.create(driver)
    val monedaPrincipal =
        MonedaPrincipalRepositoryImpl(TallybookDatabase(driver), dispatcher, TestChangeClock())
    val preferences = AppPreferencesRepositoryImpl(factory.create())
    val exporter = RecordingExporter()
    val context = koinApplication {
      modules(
          viewModelModule,
          datasetScopeModule,
          module {
            single<AppPreferencesRepository> { preferences }
            single<MonedaPrincipalRepository> { monedaPrincipal }
            single<MovimientoRepository> { ProfileFakeMovimientos() }
            single<EtiquetaRepository> { FakeEtiquetaRepository() }
            single<CategoriaRepository> { ProfileFakeCategorias }
            single<CuentaRepository> { FakeCuentaRepository() }
            single<TransferenciaRepository> { FakeTransferenciaRepository() }
            single<MovimientoExportSource> {
              RepositoryExportSource(get(), get(), get(), get(), get())
            }
            single<MovimientoExporter> { exporter }
            single { DeviceDecimalSeparatorProvider { '.' } }
            single<ProblemReportRepository> {
              ProblemReportRepositoryImpl(factory.create(PreferencesFile.DEVICE))
            }
            single { ErrorReporting(ErrorReportSink.None, preferences, CoroutineScope(dispatcher)) }
            single<Clock> {
              object : Clock {
                override fun now() = Instant.parse("2026-10-15T12:00:00Z")
              }
            }
            single<TimeZoneProvider> { TimeZoneProvider { TimeZone.UTC } }
            single<AppInfo> { AppInfo { "1.0" } }
            single<StoreLink> {
              object : StoreLink {
                override fun detailsUri(): String? = null
              }
            }
            single<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)) { dispatcher }
            single<AccountLinkRepository> { FakeAccountLinkRepository() }
            single<NetworkMonitor> {
              object : NetworkMonitor {
                override val available = flowOf(true)
              }
            }
            single {
              DatasetTransitions(
                  datasets = ActiveDatasetController(getKoin(), dispatcher),
                  accountLinks = get(),
                  sources =
                      StartupSources(
                          FakeRetainedDatasetRepository(),
                          guestUserData = { DataOutcome.Success(false) },
                      ),
                  foreground = AppForeground(),
                  scope = CoroutineScope(dispatcher),
                  stuckJoins = UpdateRequiredLedger.None,
              )
            }
          },
      )
    }
    val owner =
        object : ViewModelStoreOwner {
          override val viewModelStore = ViewModelStore()
        }
    try {
      assertEquals(DataOutcome.Success(Unit), monedaPrincipal.initialize { Moneda.COP })
      val vm =
          resolveViewModel(
              vmClass = ProfileViewModel::class,
              viewModelStore = owner.viewModelStore,
              extras = defaultExtras(owner),
              // A Google session: a guest one also needs the erasure graph, covered by
              // ProfileGuestEraseGraphHostTest.
              scope =
                  context.koin.testDatasetScope(Dataset.Google(DatasetId.random(), "subject-a")),
          )
      runCurrent()
      assertEquals(Moneda.COP, vm.uiState.value.stored?.monedaPrincipal)

      vm.onOpenSheet(ProfileSheetKind.CURRENCY)
      vm.onSelectCurrency(Moneda.ARS)
      vm.onSheetHidden()
      runCurrent()
      vm.onSelectTheme(ThemeMode.DARK)
      runCurrent()
      vm.onOpenSheet(ProfileSheetKind.LANGUAGE)
      vm.onSelectLanguage(AppLocale.PT_BR)
      vm.onSheetHidden()
      runCurrent()

      val expected = AppPreferences(ThemeMode.DARK, AppLocale.PT_BR)
      assertEquals(ProfileSettings(Moneda.ARS, expected), vm.uiState.value.stored)
      assertEquals(
          DataOutcome.Success(AppPreferencesState.Ready(expected)),
          preferences.preferences.first(),
      )
      assertEquals(
          DataOutcome.Success<Moneda?>(Moneda.ARS),
          monedaPrincipal.monedaPrincipal.first(),
      )

      vm.onExport(LABELS)
      runCurrent()
      assertEquals(ProfileExport.IDLE, vm.uiState.value.export)
      assertEquals(listOf("tallybook-2026-10-15.csv"), exporter.fileNames)
    } finally {
      owner.viewModelStore.clear()
      runCurrent()
      context.close()
      factory.close()
      driver.close()
      directory.toFile().deleteRecursively()
      Dispatchers.resetMain()
    }
  }
}

private val LABELS =
    MovimientoCsvLabels(
        "Date",
        "Type",
        "Category",
        "Parent",
        "Tags",
        "Title",
        "Description",
        "Amount",
        "Currency",
        "Expense",
        "Income",
        "Account",
        "Payment method",
        "Destination account",
        "Destination amount",
        "Destination currency",
        "Transfer",
        MedioPago.entries.associateWith { it.name },
    )

private class RecordingExporter : MovimientoExporter {
  val fileNames = mutableListOf<String>()

  override suspend fun export(
      owner: ExportOwner,
      fileName: String,
      csv: String,
  ): DataOutcome<ExportDestination> {
    fileNames += fileName
    return DataOutcome.Success(ExportDestination.DOWNLOADS)
  }
}
