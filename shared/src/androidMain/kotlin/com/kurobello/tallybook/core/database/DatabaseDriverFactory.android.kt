package com.kurobello.tallybook.core.database

import android.content.Context
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toOkioPath

internal class AndroidDatabaseDriverFactory(private val context: Context) : DatabaseDriverFactory {
  override fun createDriver(dataset: Dataset): SqlDriver =
      when (dataset) {
        Dataset.Guest ->
            AndroidSqliteDriver(TallybookDatabase.Schema, context, databaseFileName(dataset))
        // The no-backup directory keeps OS backup and device transfer from restoring a Google
        // dataset whose Drive state they cannot know.
        is Dataset.Google ->
            AndroidSqliteDriver(
                TallybookDatabase.Schema,
                context,
                databaseFileName(dataset),
                useNoBackupDirectory = true,
            )
      }

  override fun exists(dataset: Dataset): Boolean = databaseFile(dataset).exists()

  override fun googleDatasetIds(): List<DatasetId> =
      context.noBackupFilesDir.listFiles().orEmpty().mapNotNull { googleDatasetIdOf(it.name) }

  override fun deleteDatabase(dataset: Dataset) {
    deleteDatabaseFiles(FileSystem.SYSTEM, databaseFile(dataset).toOkioPath())
    // A zero-byte lock holds no data, so a failed delete must not fail the dataset's deletion.
    try {
      FileSystem.SYSTEM.delete(lockFile(dataset).toOkioPath(), mustExist = false)
    } catch (_: IOException) {
      // Left behind: the next open reuses it.
    }
  }

  /**
   * androidx.sqlite's `ProcessLock` names the file `<cacheDir>/<name>.lck`, where `name` is the
   * absolute path for the no-backup Google files and the bare file name for the guest.
   */
  private fun lockFile(dataset: Dataset): File =
      when (dataset) {
        Dataset.Guest -> File(context.cacheDir, "${databaseFileName(dataset)}.lck")
        is Dataset.Google -> File(context.cacheDir, "${databaseFile(dataset).absolutePath}.lck")
      }

  private fun databaseFile(dataset: Dataset): File =
      when (dataset) {
        Dataset.Guest -> context.getDatabasePath(databaseFileName(dataset))
        is Dataset.Google -> File(context.noBackupFilesDir, databaseFileName(dataset))
      }
}
