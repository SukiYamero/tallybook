package com.kurobello.tallybook.core.database

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

private const val GUEST_DATABASE_NAME = "tallybook.db"

private val SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

/** The guest keeps the pre-dataset file name so existing installs need no migration. */
internal fun databaseFileName(dataset: Dataset): String =
    when (dataset) {
      Dataset.Guest -> GUEST_DATABASE_NAME
      is Dataset.Google -> "tallybook-${dataset.id}.db"
    }

private val GOOGLE_FILE_NAME = Regex("tallybook-(.+)\\.db")

/**
 * The dataset a main database file name belongs to; sidecars, the guest file and others are `null`.
 */
internal fun googleDatasetIdOf(fileName: String): DatasetId? =
    GOOGLE_FILE_NAME.matchEntire(fileName)?.groupValues?.get(1)?.let(DatasetId::parse)?.takeIf {
      it != DatasetId.GUEST
    }

/**
 * Sidecars go first: a crash between the deletes must never leave a journal or WAL beside a missing
 * main file, because SQLite would replay it into a freshly created database.
 *
 * @throws IOException when a file exists but cannot be removed.
 */
internal fun deleteDatabaseFiles(fileSystem: FileSystem, database: Path) {
  SIDECAR_SUFFIXES.forEach { suffix ->
    fileSystem.delete("$database$suffix".toPath(), mustExist = false)
  }
  fileSystem.delete(database, mustExist = false)
}
