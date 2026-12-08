package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.database.TallybookDatabase
import org.koin.core.module.Module
import org.koin.dsl.module

internal expect val databaseDriverModule: Module

// Transitional bridge, removed when the repositories move into the dataset scope: global
// repositories resolve their database from the scope being opened, so they keep the guest's
// database, which stage 1 never closes while the app runs.
val databaseModule = module {
  single<TallybookDatabase> { get<ActiveDatasetController>().currentScope().get() }
}
