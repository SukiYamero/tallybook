package com.kurobello.tallybook.core.database

import kotlin.concurrent.Volatile
import okio.FileSystem
import okio.IOException
import okio.Path

/**
 * A database file whose location a platform driver chooses, so [path] is a derived guess that must
 * never turn a miss into a reported success: a delete that leaves the file behind, or that finds
 * nothing where this process just opened the database, is a failure the caller can retry.
 */
internal class ResolvedDatabaseFile(
    private val fileSystem: FileSystem,
    private val path: () -> Path,
) {
  // Only an opened-then-missing file is evidence of a wrong path; a process that never opened the
  // database may legitimately find it already erased.
  @Volatile private var opened = false

  fun markOpened() {
    opened = true
  }

  fun exists(): Boolean = fileSystem.exists(path())

  /**
   * @throws IOException when the main file is still there afterwards.
   * @throws IllegalStateException when the file was absent although this process opened it.
   */
  fun delete() {
    val database = path()
    val existed = fileSystem.exists(database)
    deleteDatabaseFiles(fileSystem, database)
    if (fileSystem.exists(database)) throw IOException("The database file survived its deletion")
    check(existed || !opened) { "The opened database was not at the resolved path" }
    opened = false
  }
}
