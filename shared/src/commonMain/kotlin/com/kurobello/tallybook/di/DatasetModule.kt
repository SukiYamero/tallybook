package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatabaseGuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.GuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
import com.kurobello.tallybook.core.data.dataset.StartupSources
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.qualifier.named
import org.koin.dsl.module

val datasetModule = module {
  single {
    ActiveDatasetController(
        koin = getKoin(),
        ioDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
    )
  }
  single<RetainedDatasetRepository> {
    RetainedDatasetRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        failures = get(),
    )
  }
  single<GuestUserDataSource> {
    DatabaseGuestUserDataSource(
        datasets = get(),
        driverFactory = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
  single { AppForeground() }
  single {
    DatasetTransitions(
        datasets = get(),
        accountLinks = get(),
        sources = StartupSources(retained = get(), guestUserData = get()),
        foreground = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
    )
  }
}
