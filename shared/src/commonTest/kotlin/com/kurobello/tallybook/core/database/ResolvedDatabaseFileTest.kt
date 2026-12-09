package com.kurobello.tallybook.core.database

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

class ResolvedDatabaseFileTest {
  private val fileSystem = FileSystem.SYSTEM
  private lateinit var directory: Path
  private lateinit var database: Path

  @BeforeTest
  fun createDirectory() {
    directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "tallybook-resolved-file-${Uuid.random()}"
    fileSystem.createDirectories(directory)
    database = directory / "tallybook.db"
  }

  @AfterTest
  fun deleteDirectory() {
    fileSystem.deleteRecursively(directory)
  }

  private fun resolved(system: FileSystem = fileSystem) = ResolvedDatabaseFile(system) { database }

  private fun create(vararg suffixes: String) {
    suffixes.forEach { fileSystem.write("$database$it".toPath()) { writeUtf8("data") } }
  }

  @Test
  fun existsFollowsTheResolvedFile() {
    val file = resolved()
    assertFalse(file.exists())

    create("")

    assertTrue(file.exists())
  }

  @Test
  fun deleteRemovesSidecarsBeforeTheMainFile() {
    create("", "-wal", "-shm", "-journal")
    val deleted = mutableListOf<String>()
    val recording =
        object : ForwardingFileSystem(fileSystem) {
          override fun delete(path: Path, mustExist: Boolean) {
            deleted += path.name
            super.delete(path, mustExist)
          }
        }
    val file = resolved(recording).also { it.markOpened() }

    file.delete()

    assertEquals("tallybook.db", deleted.last())
    assertEquals(setOf("-wal", "-shm", "-journal"), deleted.dropLast(1).map { it.drop(12) }.toSet())
    assertFalse(file.exists())
  }

  @Test
  fun deleteThrowsWhenTheMainFileSurvives() {
    create("")
    val stubborn =
        object : ForwardingFileSystem(fileSystem) {
          override fun delete(path: Path, mustExist: Boolean) {
            if (path != database) super.delete(path, mustExist)
          }
        }
    val file = resolved(stubborn).also { it.markOpened() }

    assertFailsWith<IOException> { file.delete() }

    assertTrue(fileSystem.exists(database))
  }

  @Test
  fun deleteThrowsWhenTheOpenedFileWasNotAtTheResolvedPath() {
    val file = resolved().also { it.markOpened() }

    assertFailsWith<IllegalStateException> { file.delete() }
  }

  @Test
  fun deleteKeepsFailingWhileTheOpenedFileStaysMissing() {
    val file = resolved().also { it.markOpened() }

    assertFailsWith<IllegalStateException> { file.delete() }
    assertFailsWith<IllegalStateException> { file.delete() }
  }

  @Test
  fun deleteSucceedsWhenThePresentFileIsGone() {
    create("", "-wal")
    val file = resolved().also { it.markOpened() }

    file.delete()

    assertFalse(fileSystem.exists(database))
    assertFalse(fileSystem.exists("$database-wal".toPath()))
  }

  @Test
  fun deleteSucceedsWhenAProcessThatNeverOpenedItFindsNothing() {
    resolved().delete()
  }

  @Test
  fun retryAfterASuccessfulDeleteSucceedsAndAReopenRearmsTheCheck() {
    create("")
    val file = resolved().also { it.markOpened() }
    file.delete()

    file.delete()

    file.markOpened()
    assertFailsWith<IllegalStateException> { file.delete() }
  }

  @Test
  fun aFailedDeleteKeepsTheOpenedFlagForTheRetry() {
    create("")
    var blocked = true
    val flaky =
        object : ForwardingFileSystem(fileSystem) {
          override fun delete(path: Path, mustExist: Boolean) {
            if (!blocked) super.delete(path, mustExist)
          }
        }
    val file = resolved(flaky).also { it.markOpened() }
    assertFailsWith<IOException> { file.delete() }

    blocked = false
    file.delete()

    assertFalse(fileSystem.exists(database))
  }
}
