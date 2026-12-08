package com.kurobello.tallybook.core.database

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

class DatabaseFilesTest {
  private val fileSystem = FileSystem.SYSTEM
  private lateinit var directory: Path

  @BeforeTest
  fun createDirectory() {
    directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "tallybook-database-files-${Uuid.random()}"
    fileSystem.createDirectories(directory)
  }

  @AfterTest
  fun deleteDirectory() {
    fileSystem.deleteRecursively(directory)
  }

  @Test
  fun guestKeepsTheLegacyFileName() {
    assertEquals("tallybook.db", databaseFileName(Dataset.Guest))
  }

  @Test
  fun googleFileNameEmbedsTheDatasetId() {
    val id = DatasetId.parse("0a1b2c3d-4e5f")!!

    assertEquals("tallybook-0a1b2c3d-4e5f.db", databaseFileName(Dataset.Google(id, "subject")))
  }

  @Test
  fun deletionRemovesTheMainFileAndEverySidecar() {
    val database = directory / "tallybook.db"
    val neighbour = directory / "tallybook-other.db"
    val files = listOf("", "-wal", "-shm", "-journal").map { "$database$it".toPath() }
    (files + neighbour).forEach { fileSystem.write(it) { writeUtf8("data") } }

    deleteDatabaseFiles(fileSystem, database)

    files.forEach { assertFalse(fileSystem.exists(it), "$it should be deleted") }
    assertTrue(fileSystem.exists(neighbour), "another dataset's file must survive")
  }

  @Test
  fun deletionRemovesSidecarsBeforeTheMainFile() {
    val database = directory / "tallybook.db"
    listOf("", "-wal", "-shm", "-journal").forEach {
      fileSystem.write("$database$it".toPath()) { writeUtf8("data") }
    }
    val deleted = mutableListOf<String>()
    val recording =
        object : ForwardingFileSystem(fileSystem) {
          override fun delete(path: Path, mustExist: Boolean) {
            deleted += path.name
            super.delete(path, mustExist)
          }
        }

    deleteDatabaseFiles(recording, database)

    assertEquals(
        listOf("tallybook.db-wal", "tallybook.db-shm", "tallybook.db-journal", "tallybook.db"),
        deleted,
    )
  }

  @Test
  fun deletionSucceedsWhenSomeOrAllFilesAreMissing() {
    val database = directory / "tallybook.db"
    deleteDatabaseFiles(fileSystem, database)

    fileSystem.write("$database-wal".toPath()) { writeUtf8("data") }
    deleteDatabaseFiles(fileSystem, database)

    assertFalse(fileSystem.exists("$database-wal".toPath()))
  }

  @Test
  fun deletionFailureLeavesTheMainFileInPlace() {
    val database = directory / "tallybook.db"
    fileSystem.write(database) { writeUtf8("data") }
    val failing =
        object : ForwardingFileSystem(fileSystem) {
          override fun delete(path: Path, mustExist: Boolean) {
            if (path.name.endsWith("-shm")) throw IOException("denied")
            super.delete(path, mustExist)
          }
        }

    assertFailsWith<IOException> { deleteDatabaseFiles(failing, database) }

    assertTrue(fileSystem.exists(database))
  }
}
