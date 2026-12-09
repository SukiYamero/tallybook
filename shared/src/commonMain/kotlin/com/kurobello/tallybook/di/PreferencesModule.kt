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
        failures = DeferredDataFailureReporter(inject<DataFailureReporter>()),
    )
  }
  single<InstallationIdRepository> {
    InstallationIdRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        backupExclusion = get(),
        failures = get(),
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
 * [AppPreferencesRepositoryImpl] reports through the reporter, and the reporter reads that same
 * repository for its consent switch. Resolving the reporter on first use breaks that construction
 * cycle.
 */
internal class DeferredDataFailureReporter(private val delegate: Lazy<DataFailureReporter>) :
    DataFailureReporter {
  override fun onWrite(operation: DataOperation) = delegate.value.onWrite(operation)

  override fun onFailure(operation: DataOperation, cause: Throwable) =
      delegate.value.onFailure(operation, cause)
}
