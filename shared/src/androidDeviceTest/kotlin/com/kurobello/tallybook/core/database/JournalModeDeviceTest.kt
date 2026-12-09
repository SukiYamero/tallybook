package com.kurobello.tallybook.core.database

import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.runner.RunWith

/**
 * Reads the journal mode the device really gives the app's databases, so the host's kill proofs
 * (`JournalModeKillTest`) can be matched to it. The value is in logcat under [TAG] and in the raw
 * `am instrument -r` output as `journal_mode_*` status lines.
 */
@RunWith(AndroidJUnit4::class)
class JournalModeDeviceTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext
  private val factory = AndroidDatabaseDriverFactory(context)

  @Test
  fun recordsTheJournalModeOfTheGuestDatabase() {
    val dataset = Dataset.Guest
    val file = context.getDatabasePath(databaseFileName(dataset))

    record("guest", dataset, file)
  }

  @Test
  fun recordsTheJournalModeOfAGoogleDatabase() {
    val dataset = Dataset.Google(DatasetId.parse("0a1b2c3d-4e5f")!!, "subject")
    val file = File(context.noBackupFilesDir, databaseFileName(dataset))
    try {
      record("google", dataset, file)
    } finally {
      factory.deleteDatabase(dataset)
    }
  }

  private fun record(label: String, dataset: Dataset, file: File) {
    val mode =
        factory.createDriver(dataset).use { driver ->
          // The pragma is read on a driver that has already run its schema, as in the app.
          driver.text("PRAGMA journal_mode").uppercase().also {
            report("journal_mode_$label", it)
            report("db_header_bytes_18_19_$label", headerBytes(file))
          }
        }

    assertTrue(mode in KNOWN_MODES, "Unexpected journal mode $mode for $label")
  }

  private fun report(key: String, value: String) {
    Log.i(TAG, "$key=$value")
    instrumentation.sendStatus(0, Bundle().apply { putString(key, value) })
  }

  private fun headerBytes(file: File): String =
      file.inputStream().use { input ->
        val header = ByteArray(HEADER_BYTES).also { input.read(it) }
        "0x%02x 0x%02x".format(header[WRITE_VERSION_OFFSET], header[READ_VERSION_OFFSET])
      }

  private fun SqlDriver.text(sql: String): String =
      executeQuery(
              null,
              sql,
              { cursor ->
                check(cursor.next().value) { "$sql returned no row" }
                QueryResult.Value(checkNotNull(cursor.getString(0)))
              },
              0,
          )
          .value

  private companion object {
    const val TAG = "TallybookJournalMode"
    val KNOWN_MODES = setOf("DELETE", "TRUNCATE", "PERSIST", "WAL")
    const val HEADER_BYTES = 20
    const val WRITE_VERSION_OFFSET = 18
    const val READ_VERSION_OFFSET = 19
  }
}
