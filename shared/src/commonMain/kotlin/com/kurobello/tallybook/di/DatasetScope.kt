package com.kurobello.tallybook.di

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.dataset.Dataset
import org.koin.dsl.module
import org.koin.dsl.onClose

/**
 * Everything bound to one open dataset; the controller creates the scope and declares `Dataset`.
 */
val datasetScopeModule = module {
  scope(datasetScopeQualifier) {
    scoped<SqlDriver> { get<DatabaseDriverFactory>().createDriver(get<Dataset>()) } onClose
        {
          it?.close()
        }
    scoped { TallybookDatabase(get<SqlDriver>()) }
  }
}
