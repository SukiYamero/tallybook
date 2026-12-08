package com.kurobello.tallybook.core.database

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.kurobello.tallybook.core.model.dataset.Dataset

internal class IosDatabaseDriverFactory : DatabaseDriverFactory {
  override fun createDriver(dataset: Dataset): SqlDriver =
      when (dataset) {
        Dataset.Guest -> NativeSqliteDriver(TallybookDatabase.Schema, databaseFileName(dataset))
        is Dataset.Google -> unsupported(dataset)
      }

  // The native driver chooses its own directory, so a file path for deletion needs a decision that
  // belongs to the iOS Drive increment.
  override fun deleteDatabase(dataset: Dataset) = unsupported(dataset)

  private fun unsupported(dataset: Dataset): Nothing =
      throw UnsupportedOperationException("iOS opens only the guest dataset: ${dataset.id}")
}
