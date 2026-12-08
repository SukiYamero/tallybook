package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
import org.koin.core.qualifier.named
import org.koin.dsl.module

val datasetModule = module {
  single<RetainedDatasetRepository> {
    RetainedDatasetRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        failures = get(),
    )
  }
}
