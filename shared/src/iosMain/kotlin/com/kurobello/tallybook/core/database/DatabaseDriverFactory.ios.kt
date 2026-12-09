package com.kurobello.tallybook.core.database

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseFileContext
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

internal class IosDatabaseDriverFactory : DatabaseDriverFactory {
  private val guestFile =
      ResolvedDatabaseFile(FileSystem.SYSTEM) {
        nativeDatabasePath(databaseFileName(Dataset.Guest))
      }

  override fun createDriver(dataset: Dataset): SqlDriver =
      when (dataset) {
        Dataset.Guest -> {
          guestFile.markOpened()
          NativeSqliteDriver(TallybookDatabase.Schema, databaseFileName(dataset))
        }
        is Dataset.Google -> unsupported(dataset)
      }

  override fun exists(dataset: Dataset): Boolean =
      when (dataset) {
        Dataset.Guest -> guestFile.exists()
        is Dataset.Google -> false
      }

  override fun googleDatasetIds(): List<DatasetId> = emptyList()

  override fun deleteDatabase(dataset: Dataset) =
      when (dataset) {
        Dataset.Guest -> guestFile.delete()
        is Dataset.Google -> unsupported(dataset)
      }

  private fun unsupported(dataset: Dataset): Nothing =
      throw UnsupportedOperationException("iOS opens only the guest dataset: ${dataset.id}")
}

/**
 * Where the native driver opens [name]: its own resolution, so the path follows a library upgrade
 * instead of a copied formula. A null base path is what the driver passes when none is configured.
 */
internal fun nativeDatabasePath(name: String): Path =
    DatabaseFileContext.databasePath(name, null).toPath()
