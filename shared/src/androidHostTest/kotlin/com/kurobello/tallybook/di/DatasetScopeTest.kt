package com.kurobello.tallybook.di

import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.AppDisplayViewModel
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.voice.UnavailableVoiceDictation
import com.kurobello.tallybook.core.data.voice.VoiceDictation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.InMemoryDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackQueue
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackViewModel
import com.kurobello.tallybook.feature.accounts.viewmodel.AccountsViewModel
import com.kurobello.tallybook.feature.accounts.viewmodel.QuickCuentaViewModel
import com.kurobello.tallybook.feature.budgets.viewmodel.BudgetsViewModel
import com.kurobello.tallybook.feature.categories.viewmodel.CategoriesViewModel
import com.kurobello.tallybook.feature.categories.viewmodel.QuickCategoryViewModel
import com.kurobello.tallybook.feature.driveprobe.viewmodel.DriveProbeViewModel
import com.kurobello.tallybook.feature.history.viewmodel.HistoryViewModel
import com.kurobello.tallybook.feature.home.HomeViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoViewModel
import com.kurobello.tallybook.feature.movimientos.viewmodel.ManageMovimientoViewModel
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileViewModel
import com.kurobello.tallybook.feature.recurrentes.viewmodel.RecurrentesViewModel
import com.kurobello.tallybook.feature.search.viewmodel.SearchViewModel
import com.kurobello.tallybook.feature.statistics.viewmodel.StatisticsViewModel
import com.kurobello.tallybook.feature.tags.viewmodel.TagsViewModel
import com.kurobello.tallybook.feature.transfers.viewmodel.ManageTransferenciaViewModel
import com.kurobello.tallybook.feature.transfers.viewmodel.RecentTransferenciasViewModel
import kotlin.io.path.createTempDirectory
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.KoinApplication
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.error.NoDefinitionFoundException
import org.koin.core.parameter.ParametersDefinition
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.viewmodel.defaultExtras
import org.koin.viewmodel.resolveViewModel
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatasetScopeTest {

  @Test
  @OptIn(KoinInternalApi::class)
  fun `shell view models resolve inside the dataset scope and not from the root`() {
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    val directory = createTempDirectory("tallybook-dataset-scope-")
    TallybookDatabase.Schema.create(driver)
    val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    val application = koinApplication {
      androidContext(activity.applicationContext)
      allowOverride(true)
      modules(
          appModules +
              module {
                single<DatabaseDriverFactory> { InMemoryDatabaseDriverFactory(driver) }
                single<PreferencesPathProvider> {
                  object : PreferencesPathProvider {
                    override fun path(file: PreferencesFile) = "$directory/${file.fileName}"
                  }
                }
                single<DeviceLocaleProvider> {
                  object : DeviceLocaleProvider {
                    override fun currentLanguageTag() = "es-CO"
                  }
                }
                single<VoiceDictation> { UnavailableVoiceDictation }
                single<GoogleAccessClient> { GoogleAccessClient.Unsupported }
                single { CategorySeedProvider { "Category" } }
                single { CuentaSeedProvider(get()) { "Cash" } }
              }
      )
    }
    val stores = mutableListOf<ViewModelStore>()

    try {
      val controller = application.koin.get<ActiveDatasetController>()
      val scope =
          assertIs<DataOutcome.Success<DatasetSession>>(
                  runBlocking { controller.open(Dataset.Guest) }
              )
              .data
              .scope
      val queue =
          application.resolve(ManagementFeedbackViewModel::class, scope, activity, stores).queue
      val cases = shellViewModels(queue)

      cases.forEach { case ->
        assertNotNull(case.resolveIn(application, scope, activity, stores), case.name)
        assertFailsWith<NoDefinitionFoundException>(case.name) {
          case.resolveIn(application, application.koin.scopeRegistry.rootScope, activity, stores)
        }
      }
      assertNotNull(
          application.resolve(
              AppDisplayViewModel::class,
              application.koin.scopeRegistry.rootScope,
              activity,
              stores,
          )
      )
    } finally {
      stores.forEach(ViewModelStore::clear)
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
      driver.close()
      directory.toFile().deleteRecursively()
    }
  }
}

private class ShellViewModelCase(
    val name: String,
    private val resolve:
        (KoinApplication, Scope, ComponentActivity, MutableList<ViewModelStore>) -> ViewModel,
) {
  fun resolveIn(
      application: KoinApplication,
      scope: Scope,
      activity: ComponentActivity,
      stores: MutableList<ViewModelStore>,
  ) = resolve(application, scope, activity, stores)
}

private inline fun <reified T : ViewModel> shellCase(
    noinline parameters: ParametersDefinition? = null
) =
    ShellViewModelCase(T::class.simpleName.orEmpty()) { application, scope, activity, stores ->
      application.resolve(T::class, scope, activity, stores, parameters)
    }

private fun shellViewModels(queue: ManagementFeedbackQueue) =
    listOf(
        shellCase<DriveProbeViewModel>(),
        shellCase<HomeViewModel>(),
        shellCase<HistoryViewModel> { parametersOf("Unknown") },
        shellCase<AddMovimientoViewModel>(),
        shellCase<ManagementFeedbackViewModel>(),
        shellCase<ManageMovimientoViewModel> { parametersOf(queue) },
        shellCase<QuickCategoryViewModel>(),
        shellCase<SearchViewModel> { parametersOf("Unknown") },
        shellCase<StatisticsViewModel>(),
        shellCase<ProfileViewModel>(),
        shellCase<CategoriesViewModel>(),
        shellCase<TagsViewModel>(),
        shellCase<AccountsViewModel>(),
        shellCase<QuickCuentaViewModel>(),
        shellCase<BudgetsViewModel>(),
        shellCase<RecurrentesViewModel>(),
        shellCase<ManageTransferenciaViewModel> { parametersOf(queue) },
        shellCase<RecentTransferenciasViewModel>(),
    )

@OptIn(KoinInternalApi::class)
private fun <T : ViewModel> KoinApplication.resolve(
    vmClass: KClass<T>,
    scope: Scope,
    activity: ComponentActivity,
    stores: MutableList<ViewModelStore>,
    parameters: ParametersDefinition? = null,
): T {
  val store = ViewModelStore().also(stores::add)
  return resolveViewModel(
      vmClass = vmClass,
      viewModelStore = store,
      extras = defaultExtras(activity),
      scope = scope,
      parameters = parameters,
  )
}
