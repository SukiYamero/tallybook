package com.kurobello.tallybook.core.database

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId

internal class InMemoryDatabaseDriverFactory(private val driver: SqlDriver) :
    DatabaseDriverFactory {
  override fun createDriver(dataset: Dataset): SqlDriver = driver

  override fun exists(dataset: Dataset.Google): Boolean = true

  override fun googleDatasetIds(): List<DatasetId> = emptyList()

  override fun deleteDatabase(dataset: Dataset) = Unit
}
