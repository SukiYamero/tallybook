package com.kurobello.tallybook.core.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.kurobello.tallybook.core.model.dataset.Dataset
import java.io.File
import okio.FileSystem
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
                FrameworkSQLiteOpenHelperFactory()
                    .create(
                        SupportSQLiteOpenHelper.Configuration.builder(context)
                            .name(databaseFileName(dataset))
                            .callback(AndroidSqliteDriver.Callback(TallybookDatabase.Schema))
                            .noBackupDirectory(true)
                            .build()
                    )
            )
      }

  override fun deleteDatabase(dataset: Dataset) {
    deleteDatabaseFiles(FileSystem.SYSTEM, databaseFile(dataset).toOkioPath())
  }

  private fun databaseFile(dataset: Dataset): File =
      when (dataset) {
        Dataset.Guest -> context.getDatabasePath(databaseFileName(dataset))
        is Dataset.Google -> File(context.noBackupFilesDir, databaseFileName(dataset))
      }
}
