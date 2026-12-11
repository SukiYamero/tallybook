package com.kurobello.tallybook.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.kurobello.tallybook.core.data.ActividadRepository
import com.kurobello.tallybook.core.data.ActividadRepositoryImpl
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategoriaRepositoryImpl
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.CorreccionFraseRepository
import com.kurobello.tallybook.core.data.CorreccionFraseRepositoryImpl
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.CuentaRepositoryImpl
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.EtiquetaRepositoryImpl
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.MonedaPrincipalRepositoryImpl
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.MovimientoRepositoryImpl
import com.kurobello.tallybook.core.data.PresupuestoRepository
import com.kurobello.tallybook.core.data.PresupuestoRepositoryImpl
import com.kurobello.tallybook.core.data.RecurrenciaRepository
import com.kurobello.tallybook.core.data.RecurrenciaRepositoryImpl
import com.kurobello.tallybook.core.data.SaldoRepository
import com.kurobello.tallybook.core.data.SaldoRepositoryImpl
import com.kurobello.tallybook.core.data.SeedLocalizer
import com.kurobello.tallybook.core.data.StatisticsRepository
import com.kurobello.tallybook.core.data.StatisticsRepositoryImpl
import com.kurobello.tallybook.core.data.TransferenciaRepository
import com.kurobello.tallybook.core.data.TransferenciaRepositoryImpl
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.data.export.DatabaseMovimientoExportSource
import com.kurobello.tallybook.core.data.export.MovimientoExportSource
import com.kurobello.tallybook.core.data.initialMonedaPrincipal
import com.kurobello.tallybook.core.data.legacyMonedaPrincipal
import com.kurobello.tallybook.core.data.maxStoredChangeStamp
import com.kurobello.tallybook.core.data.removeLegacyMonedaPrincipal
import com.kurobello.tallybook.core.data.seedDefaultCuenta
import com.kurobello.tallybook.core.data.sync.ClockGuard
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * Everything that reads or writes the open dataset's database lives in the dataset scope. The seed
 * providers hold no dataset state, so they stay global and tests swap their resource lookup once.
 */
val repositoryModule = module {
  single { CategorySeedProvider() }
  single { CuentaSeedProvider(clock = get()) }

  scope(datasetScopeQualifier) {
    scoped<MovimientoRepository> {
      MovimientoRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<CategoriaRepository> {
      CategoriaRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          idGenerator = get(),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<EtiquetaRepository> {
      EtiquetaRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          idGenerator = get(),
          clock = get(),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<CuentaRepository> {
      CuentaRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          idGenerator = get(),
          clock = get(),
          changeClock = get(),
          failures = get(),
          locksCurrencyAndType = get<Dataset>() is Dataset.Google,
      )
    }
    scoped<TransferenciaRepository> {
      TransferenciaRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          clock = get(),
          timeZoneProvider = get(),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<RecurrenciaRepository> {
      RecurrenciaRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          idGenerator = get(),
          clock = get(),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<PresupuestoRepository> {
      PresupuestoRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          idGenerator = get(),
          clock = get(),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<CorreccionFraseRepository> {
      CorreccionFraseRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          changeClock = get(),
          failures = get(),
      )
    }
    scoped<MonedaPrincipalRepository> {
      MonedaPrincipalRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          changeClock = get(),
          failures = get(),
          initialStamp = seedStampOf(get<Dataset>(), get()),
      )
    }
    scoped { SeedLocalizer(categoriaRepository = get(), categorySeedProvider = get()) }
    scoped {
      val database = get<TallybookDatabase>()
      val dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO))
      val failures = get<DataFailureReporter>()
      val idGenerator = get<IdGenerator>()
      val localeProvider = get<DeviceLocaleProvider>()
      val legacyDataStore = get<DataStore<Preferences>>()
      // The pre-dataset currency belongs to the install's first dataset; any other one starts from
      // the region default and must leave the legacy value for the guest to migrate.
      val ownsLegacyMoneda = get<Dataset>() == Dataset.Guest
      val seedStamp = seedStampOf(get<Dataset>(), get())
      LocalDataBootstrapper(
          monedaPrincipal = get(),
          initialMoneda =
              initialMonedaPrincipal(
                  legacyMoneda = {
                    if (ownsLegacyMoneda) legacyDataStore.legacyMonedaPrincipal() else null
                  },
                  localeProvider = localeProvider,
              ),
          removeLegacyMoneda = {
            if (ownsLegacyMoneda) legacyDataStore.removeLegacyMonedaPrincipal()
          },
          categoriaRepository = get(),
          categorySeedProvider = get(),
          cuentaSeedProvider = get(),
          seedDefaultCuenta = {
            database.seedDefaultCuenta(it, idGenerator, dispatcher, failures, seedStamp)
          },
          changeClock = get(),
          storedMaxChangeStamp = { database.maxStoredChangeStamp(dispatcher, failures) },
          failures = failures,
          stampsSeedRows = get<Dataset>() is Dataset.Google,
      )
    }
    scoped<SaldoRepository> {
      SaldoRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          failures = get(),
      )
    }
    scoped<ActividadRepository> {
      ActividadRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          failures = get(),
      )
    }
    scoped<StatisticsRepository> {
      StatisticsRepositoryImpl(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          failures = get(),
      )
    }
    scoped<MovimientoExportSource> {
      DatabaseMovimientoExportSource(
          database = get(),
          dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
          failures = get(),
      )
    }
    scoped { SyncStateStore(database = get(), dispatcher = get(named(DispatcherQualifier.IO))) }
    scoped { SyncCodec() }
    scoped {
      SyncLocalStore(
          database = get(),
          stateStore = get(),
          dispatcher = get(named(DispatcherQualifier.IO)),
          node = get<InstallationIdRepository>()::nodeId,
      )
    }
    scoped { ClockGuard(get(), get(), get()) }
  }
}

// A guest's seeded rows keep SEED; a Google dataset's rows must converge by last writer wins.
private fun seedStampOf(dataset: Dataset, changeClock: ChangeClock): () -> ChangeStamp =
    if (dataset is Dataset.Google) changeClock::next
    else {
      { ChangeStamp.SEED }
    }
