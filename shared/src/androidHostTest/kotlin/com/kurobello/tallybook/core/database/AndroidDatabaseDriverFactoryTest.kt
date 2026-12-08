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
  fun `deleting a missing dataset is a no-op`() {
    factory.deleteDatabase(google)
    factory.deleteDatabase(Dataset.Guest)
  }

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
