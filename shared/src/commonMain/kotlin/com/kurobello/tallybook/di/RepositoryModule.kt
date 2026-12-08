package com.kurobello.tallybook.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.kurobello.tallybook.core.data.ActividadRepository
import com.kurobello.tallybook.core.data.ActividadRepositoryImpl
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategoriaRepositoryImpl
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CorreccionFraseRepository
import com.kurobello.tallybook.core.data.CorreccionFraseRepositoryImpl
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.CuentaRepositoryImpl
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.EtiquetaRepositoryImpl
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
import com.kurobello.tallybook.core.data.export.DatabaseMovimientoExportSource
import com.kurobello.tallybook.core.data.export.MovimientoExportSource
import com.kurobello.tallybook.core.data.initialMonedaPrincipal
import com.kurobello.tallybook.core.data.legacyMonedaPrincipal
import com.kurobello.tallybook.core.data.maxStoredChangeStamp
import com.kurobello.tallybook.core.data.removeLegacyMonedaPrincipal
import com.kurobello.tallybook.core.data.seedDefaultCuenta
import com.kurobello.tallybook.core.database.TallybookDatabase
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.qualifier.named
import org.koin.dsl.module

val repositoryModule = module {
  single<MovimientoRepository> {
    MovimientoRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        changeClock = get(),
        failures = get(),
    )
  }
  single<CategoriaRepository> {
    CategoriaRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        idGenerator = get(),
        changeClock = get(),
        failures = get(),
    )
  }
  single<EtiquetaRepository> {
    EtiquetaRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        idGenerator = get(),
        clock = get(),
        changeClock = get(),
        failures = get(),
    )
  }
  single<CuentaRepository> {
    CuentaRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        idGenerator = get(),
        clock = get(),
        changeClock = get(),
        failures = get(),
    )
  }
  single<TransferenciaRepository> {
    TransferenciaRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        clock = get(),
        timeZoneProvider = get(),
        changeClock = get(),
        failures = get(),
    )
  }
  single<RecurrenciaRepository> {
    RecurrenciaRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        idGenerator = get(),
        clock = get(),
        changeClock = get(),
        failures = get(),
    )
  }
  single<PresupuestoRepository> {
    PresupuestoRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        idGenerator = get(),
        clock = get(),
        changeClock = get(),
        failures = get(),
    )
  }
  single<CorreccionFraseRepository> {
    CorreccionFraseRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        changeClock = get(),
        failures = get(),
    )
  }
  single<MonedaPrincipalRepository> {
    MonedaPrincipalRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        changeClock = get(),
        failures = DeferredDataFailureReporter(inject<DataFailureReporter>()),
    )
  }
  single { CategorySeedProvider() }
  single { SeedLocalizer(categoriaRepository = get(), categorySeedProvider = get()) }
  single { CuentaSeedProvider(clock = get()) }
  single {
    val database = get<TallybookDatabase>()
    val dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO))
    val failures = get<DataFailureReporter>()
    val localeProvider = get<DeviceLocaleProvider>()
    val legacyDataStore = get<DataStore<Preferences>>()
    LocalDataBootstrapper(
        monedaPrincipal = get(),
        initialMoneda =
            initialMonedaPrincipal(legacyDataStore::legacyMonedaPrincipal, localeProvider),
        removeLegacyMoneda = legacyDataStore::removeLegacyMonedaPrincipal,
        categoriaRepository = get(),
        categorySeedProvider = get(),
        cuentaSeedProvider = get(),
        seedDefaultCuenta = { database.seedDefaultCuenta(it, get(), dispatcher, failures) },
        changeClock = get(),
        storedMaxChangeStamp = { database.maxStoredChangeStamp(dispatcher, failures) },
        failures = failures,
    )
  }
  single<SaldoRepository> {
    SaldoRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
  single<ActividadRepository> {
    ActividadRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
  single<StatisticsRepository> {
    StatisticsRepositoryImpl(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
  single<MovimientoExportSource> {
    DatabaseMovimientoExportSource(
        database = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
}
