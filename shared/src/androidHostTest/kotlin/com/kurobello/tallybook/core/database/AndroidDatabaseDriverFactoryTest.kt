package com.kurobello.tallybook.core.database

import android.content.Context
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidDatabaseDriverFactoryTest {
  private val context: Context = RuntimeEnvironment.getApplication()
  private val factory = AndroidDatabaseDriverFactory(context)
  private val google = Dataset.Google(DatasetId.parse("0a1b2c3d-4e5f")!!, "subject")

  @Test
  fun `guest database stays in the regular databases directory`() {
    factory.createDriver(Dataset.Guest).use { materialize(it) }

    assertTrue(context.getDatabasePath("tallybook.db").exists())
  }

  @Test
  fun `google database lives in the no backup directory`() {
    factory.createDriver(google).use { materialize(it) }

    assertTrue(File(context.noBackupFilesDir, "tallybook-0a1b2c3d-4e5f.db").exists())
    assertFalse(context.getDatabasePath("tallybook-0a1b2c3d-4e5f.db").exists())
  }

  @Test
  fun `datasets open independent files`() {
    factory.createDriver(Dataset.Guest).use {
      it.execute(null, "CREATE TABLE marker (id INTEGER)", 0)
    }

    factory.createDriver(google).use { assertEquals(0L, markerCount(it)) }
  }

  @Test
  fun `deleting a google dataset removes its files and leaves the guest`() {
    factory.createDriver(Dataset.Guest).use { materialize(it) }
    factory.createDriver(google).use { materialize(it) }

    factory.deleteDatabase(google)

    assertFalse(File(context.noBackupFilesDir, "tallybook-0a1b2c3d-4e5f.db").exists())
    assertTrue(context.getDatabasePath("tallybook.db").exists())
  }

  @Test
  fun `deleting a google dataset leaves no file named after it`() {
    assumeHostCanCreateGoogleLockFile()
    val other = Dataset.Google(DatasetId.parse("9f8e7d6c-5b4a")!!, "other")
    factory.createDriver(google).use { materialize(it) }
    factory.createDriver(other).use { materialize(it) }
    factory.createDriver(Dataset.Guest).use { materialize(it) }
    val otherFiles = filesNamed("9f8e7d6c-5b4a")
    val guestFiles = filesNamed("tallybook.db")
    assertTrue(filesNamed("0a1b2c3d-4e5f").any { it.name.endsWith(".lck") })

    factory.deleteDatabase(google)

    assertEquals(emptyList(), filesNamed("0a1b2c3d-4e5f"))
    assertEquals(otherFiles, filesNamed("9f8e7d6c-5b4a"))
    assertEquals(guestFiles, filesNamed("tallybook.db"))
  }

  @Test
  fun `deleting the guest removes its lock file and leaves a google dataset`() {
    factory.createDriver(Dataset.Guest).use { materialize(it) }
    factory.createDriver(google).use { materialize(it) }
    val googleFiles = filesNamed("0a1b2c3d-4e5f")
    assertTrue(File(context.cacheDir, "tallybook.db.lck").exists())

    factory.deleteDatabase(Dataset.Guest)

    assertEquals(emptyList(), filesNamed("tallybook.db"))
    assertEquals(googleFiles, filesNamed("0a1b2c3d-4e5f"))
  }

  @Test
  fun `a lock file that cannot be removed does not fail the deletion`() {
    assumeHostCanCreateGoogleLockFile()
    factory.createDriver(google).use { materialize(it) }
    val lock = filesNamed("0a1b2c3d-4e5f").single { it.name.endsWith(".lck") }
    // A non-empty directory in the lock's place makes its delete fail.
    assertTrue(lock.delete())
    assertTrue(File(lock, "blocker").apply { parentFile!!.mkdirs() }.createNewFile())

    factory.deleteDatabase(google)

    assertFalse(File(context.noBackupFilesDir, "tallybook-0a1b2c3d-4e5f.db").exists())
    assertTrue(lock.isDirectory)
  }

  @Test
  fun `deleting a missing dataset is a no-op`() {
    factory.deleteDatabase(google)
    factory.deleteDatabase(Dataset.Guest)
  }

  // The Google lock's name embeds an absolute path, which Windows rejects because of the drive
  // colon.
  private fun assumeHostCanCreateGoogleLockFile() {
    assumeTrue(File.separatorChar == '/')
  }

  private fun filesNamed(fragment: String): List<File> =
      context.filesDir.parentFile!!.walkTopDown().filter { fragment in it.name }.sorted().toList()

  private fun materialize(driver: SqlDriver) {
    markerCount(driver)
  }

  private fun markerCount(driver: SqlDriver): Long? =
      driver
          .executeQuery(
              null,
              "SELECT COUNT(*) FROM sqlite_master WHERE name = 'marker'",
              { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
              0,
          )
          .value
}
