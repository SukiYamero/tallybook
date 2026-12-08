package com.kurobello.tallybook.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.AppPreferencesRepositoryImpl
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.InstallationIdRepositoryImpl
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.ProblemReportRepository
import com.kurobello.tallybook.core.data.ProblemReportRepositoryImpl
import com.kurobello.tallybook.core.model.DataOperation
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

internal expect val preferencesModule: Module

val preferencesDataModule = module {
  single {
    PreferencesDataStoreFactory(
        pathProvider = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
    )
  }
  single<DataStore<Preferences>> { get<PreferencesDataStoreFactory>().create(PreferencesFile.APP) }
  single<DataStore<Preferences>>(named(PreferencesFile.DEVICE)) {
    get<PreferencesDataStoreFactory>().create(PreferencesFile.DEVICE)
  }
  single<AppPreferencesRepository> {
    AppPreferencesRepositoryImpl(
        dataStore = get(),
        monedaPrincipalRepository = get(),
        failures = DeferredDataFailureReporter(inject<DataFailureReporter>()),
    )
  }
  single<InstallationIdRepository> {
    InstallationIdRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        backupExclusion = get(),
        failures = DeferredDataFailureReporter(inject<DataFailureReporter>()),
    )
  }
  single<ProblemReportRepository> {
    ProblemReportRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        failures = get(),
    )
  }
}

/**
 * The reporter reads the preferences repository for its consent switch, and that repository reads
 * the dataset currency stamped by the change clock, which reads the installation id. Those
 * repositories resolve the reporter on first use instead of at construction to avoid a Koin cycle.
 */
internal class DeferredDataFailureReporter(private val delegate: Lazy<DataFailureReporter>) :
    DataFailureReporter {
  override fun onWrite(operation: DataOperation) = delegate.value.onWrite(operation)

  override fun onFailure(operation: DataOperation, cause: Throwable) =
      delegate.value.onFailure(operation, cause)
}
