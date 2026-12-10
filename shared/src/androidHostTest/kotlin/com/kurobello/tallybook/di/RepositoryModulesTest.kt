package com.kurobello.tallybook.di

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.AppDisplayViewModel
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.ActividadRepository
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.PresupuestoRepository
import com.kurobello.tallybook.core.data.RecurrenciaRepository
import com.kurobello.tallybook.core.data.SaldoRepository
import com.kurobello.tallybook.core.data.SeedLocalizer
import com.kurobello.tallybook.core.data.StatisticsRepository
import com.kurobello.tallybook.core.data.TransferenciaRepository
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetAssociation
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.entry.CategorySuggester
import com.kurobello.tallybook.core.data.entry.MovimientoPhraseParser
import com.kurobello.tallybook.core.data.export.MovimientoExportSource
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.voice.UnavailableVoiceDictation
import com.kurobello.tallybook.core.data.voice.VoiceDictation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.InMemoryDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackViewModel
import com.kurobello.tallybook.feature.home.HomeViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.ManageMovimientoViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.MovimientoEntryEngine
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import com.kurobello.tallybook.feature.transfers.viewmodel.ManageTransferenciaViewModel
import com.kurobello.tallybook.feature.transfers.viewmodel.RecentTransferenciasViewModel
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.koin.core.error.NoDefinitionFoundException
import org.koin.core.parameter.parametersOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class RepositoryModulesTest {

  @Test
  fun `app modules resolve repositories entry engine and form view models`() {
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    val directory = createTempDirectory("tallybook-repositories-")
    TallybookDatabase.Schema.create(driver)
    val testDriverModule = module {
      single<DatabaseDriverFactory> { InMemoryDatabaseDriverFactory(driver) }
      single<PreferencesPathProvider> {
        RepositoryTestPreferencesPathProvider(directory.toString())
      }
      single<DeviceLocaleProvider> { RepositoryTestDeviceLocaleProvider() }
      // The Android recognizer needs an Android context this JVM test does not start Koin with.
      single<VoiceDictation> { UnavailableVoiceDictation }
      single<GoogleAccessClient> { GoogleAccessClient.Unsupported }
      // The Android monitor needs an Android context this JVM test does not start Koin with.
      single<NetworkMonitor> {
        object : NetworkMonitor {
          override val available = flowOf(true)
        }
      }
      single { CategorySeedProvider { "Category" } }
      // Opening the guest dataset seeds its default cuenta; a resource-backed name would throw here
      // because this JVM test has no Compose resources runtime.
      single { CuentaSeedProvider(get()) { "Cash" } }
    }
    val application = koinApplication {
      allowOverride(true)
      modules(appModules + testDriverModule)
    }

    try {
      assertFailsWith<NoDefinitionFoundException> { application.koin.get<TallybookDatabase>() }
      assertNotNull(application.koin.get<AppDisplayViewModel>())
      assertNotNull(application.koin.get<ErrorReporting>())
      assertNotNull(application.koin.get<AccountLinkRepository>())
      val controller = application.koin.get<ActiveDatasetController>()
      val datasetScope =
          assertIs<DataOutcome.Success<DatasetSession>>(
                  runBlocking { controller.open(Dataset.Guest) }
              )
              .data
              .scope
      assertNotNull(datasetScope.get<MovimientoRepository>())
      assertNotNull(datasetScope.get<CategoriaRepository>())
      assertNotNull(datasetScope.get<EtiquetaRepository>())
      assertNotNull(datasetScope.get<CuentaRepository>())
      assertNotNull(datasetScope.get<TransferenciaRepository>())
      assertNotNull(datasetScope.get<RecurrenciaRepository>())
      assertNotNull(datasetScope.get<PresupuestoRepository>())
      assertNotNull(datasetScope.get<SaldoRepository>())
      assertNotNull(datasetScope.get<ActividadRepository>())
      assertNotNull(datasetScope.get<StatisticsRepository>())
      assertNotNull(datasetScope.get<MovimientoExportSource>())
      assertNotNull(application.koin.get<CategorySeedProvider>())
      assertNotNull(datasetScope.get<SeedLocalizer>())
      assertNotNull(datasetScope.get<LocalDataBootstrapper>())
      assertNotNull(application.koin.get<AppStartupViewModel>())
      assertNotNull(application.koin.get<DatasetTransitions>())
      assertNotNull(application.koin.get<DatasetAssociation>())
      assertNotNull(
          application.koin.get<OnboardingViewModel> { parametersOf(OnboardingEntry.FirstLaunch) }
      )
      assertNotNull(datasetScope.get<HomeViewModel>())
      assertNotNull(application.koin.get<MovimientoPhraseParser>())
      assertNotNull(application.koin.get<CategorySuggester>())
      assertNotNull(application.koin.get<MovimientoEntryEngine>())
      assertNotNull(datasetScope.get<AddMovimientoViewModel>())
      val feedback = datasetScope.get<ManagementFeedbackViewModel>()
      assertNotNull(datasetScope.get<ManageMovimientoViewModel> { parametersOf(feedback.queue) })
      assertNotNull(datasetScope.get<ManageTransferenciaViewModel> { parametersOf(feedback.queue) })
      assertNotNull(datasetScope.get<RecentTransferenciasViewModel>())
    } finally {
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
      driver.close()
      directory.toFile().deleteRecursively()
    }
  }
}

private class RepositoryTestPreferencesPathProvider(
    private val directory: String,
) : PreferencesPathProvider {
  override fun path(file: PreferencesFile): String = "$directory/${file.fileName}"
}

private class RepositoryTestDeviceLocaleProvider : DeviceLocaleProvider {
  override fun currentLanguageTag(): String = "es-CO"
}
