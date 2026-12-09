package com.kurobello.tallybook.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.ActividadRepository
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CorreccionFraseRepository
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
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
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.export.MovimientoExportSource
import com.kurobello.tallybook.core.data.legacyMonedaPrincipal
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.ClockGuard
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.voice.UnavailableVoiceDictation
import com.kurobello.tallybook.core.data.voice.VoiceDictation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.koin.core.KoinApplication
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.error.NoDefinitionFoundException
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class DatasetBoundDefinitionsTest {

  @Test
  @OptIn(KoinInternalApi::class)
  fun `every dataset-bound definition resolves in the scope and fails from the root`() =
      withApplication { application ->
        val scope = application.open(Dataset.Guest).scope
        val root = application.koin.scopeRegistry.rootScope

        datasetBoundTypes.forEach { type ->
          assertNotNull(scope.get(type), type.simpleName)
          assertFailsWith<NoDefinitionFoundException>(type.simpleName) { root.get(type) }
        }
      }

  @Test
  fun `a Google dataset seeds its cash cuenta and currency with real stamps and the guest keeps SEED`() =
      withApplication { application ->
        val google = Dataset.Google(DatasetId.random(), "subject-1")

        val guestStamps = application.open(Dataset.Guest).seededStamps()
        val googleStamps = application.open(google).seededStamps()

        assertEquals(setOf("cuenta", "dataset_preference"), guestStamps.keys)
        assertEquals(guestStamps.keys, googleStamps.keys)
        assertTrue(guestStamps.values.all { it == ChangeStamp.SEED })
        assertTrue(googleStamps.values.none { it == ChangeStamp.SEED })
      }

  @Test
  fun `a Google dataset starts with the region currency and only the guest takes the legacy one`() =
      withApplication { application ->
        val google = Dataset.Google(DatasetId.random(), "subject-1")
        val legacyStore = application.koin.get<DataStore<Preferences>>()
        runBlocking { legacyStore.edit { it[stringPreferencesKey("moneda_principal")] = "USD" } }

        assertEquals(Moneda.COP, application.open(google).storedMoneda())
        assertEquals(Moneda.USD, runBlocking { legacyStore.legacyMonedaPrincipal() })

        assertEquals(Moneda.USD, application.open(Dataset.Guest).storedMoneda())
        assertNull(runBlocking { legacyStore.legacyMonedaPrincipal() })

        assertEquals(Moneda.COP, application.open(google).storedMoneda())
      }
}

private val datasetBoundTypes: List<KClass<*>> =
    listOf(
        TallybookDatabase::class,
        SyncStateStore::class,
        SyncLocalStore::class,
        SyncCodec::class,
        ClockGuard::class,
        MovimientoRepository::class,
        CategoriaRepository::class,
        EtiquetaRepository::class,
        CuentaRepository::class,
        TransferenciaRepository::class,
        RecurrenciaRepository::class,
        PresupuestoRepository::class,
        CorreccionFraseRepository::class,
        MonedaPrincipalRepository::class,
        SaldoRepository::class,
        ActividadRepository::class,
        StatisticsRepository::class,
        MovimientoExportSource::class,
        SeedLocalizer::class,
        LocalDataBootstrapper::class,
    )

private fun KoinApplication.open(dataset: Dataset): DatasetSession =
    when (
        val outcome = runBlocking {
          koin.get<ActiveDatasetController>().open(dataset, DatasetAccess.Linked)
        }
    ) {
      is DataOutcome.Success -> outcome.data
      is DataOutcome.Failure -> throw AssertionError("Opening $dataset failed", outcome.error)
    }

private fun DatasetSession.seededStamps(): Map<String, ChangeStamp> =
    scope
        .get<TallybookDatabase>()
        .selectAllAggregates()
        .filter { it.key.table == "cuenta" || it.key.table == "dataset_preference" }
        .associate { it.key.table to it.stamp }

private fun DatasetSession.storedMoneda(): Moneda? = runBlocking {
  val outcome = scope.get<MonedaPrincipalRepository>().monedaPrincipal.first()
  assertIs<DataOutcome.Success<Moneda?>>(outcome).data
}

private fun withApplication(block: (KoinApplication) -> Unit) {
  val directory = createTempDirectory("tallybook-dataset-bound-")
  val application = datasetApplication(directory)
  try {
    block(application)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
  }
}

// One database file per dataset: the in-memory factory would share a single database between them.
internal fun datasetApplication(
    directory: Path,
    developmentToolsEnabled: Boolean = false,
    overrides: List<Module> = emptyList(),
): KoinApplication = koinApplication {
  allowOverride(true)
  modules(
      appModulesFor(developmentToolsEnabled) +
          module {
            single<DatabaseDriverFactory> { FileDatabaseDriverFactory(directory.toFile()) }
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
            single<NetworkMonitor> {
              object : NetworkMonitor {
                override val available = MutableStateFlow(true)
              }
            }
            single { CategorySeedProvider { "Category" } }
            single { CuentaSeedProvider(get()) { "Cash" } }
          } +
          overrides
  )
}
