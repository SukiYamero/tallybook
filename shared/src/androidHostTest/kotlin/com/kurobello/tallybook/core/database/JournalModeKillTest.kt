package com.kurobello.tallybook.core.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a SIGKILL leaves a rollback-journal database in, replayed by copying the files while a
 * transaction is open, which is what the simulation's kill does. The Xiaomi's databases use a
 * rollback journal; which one is read from the device, so each mode has its own tests and the
 * device's mode names the ones that apply.
 */
class JournalModeKillTest {
  private val directories = mutableListOf<File>()
  private val drivers = mutableListOf<SqlDriver>()

  @AfterTest
  fun cleanUp() {
    drivers.forEach { runCatching(it::close) }
    directories.forEach(File::deleteRecursively)
  }

  @Test
  fun `host default journal mode is DELETE`() {
    val driver = open(newDirectory(), mode = null)

    assertEquals("delete", journalMode(driver))
  }

  @Test
  fun `DELETE - a transaction committed before the snapshot survives the boot`() =
      committedSurvives(JOURNAL_DELETE)

  @Test
  fun `TRUNCATE - a transaction committed before the snapshot survives the boot`() =
      committedSurvives(JOURNAL_TRUNCATE)

  @Test
  fun `PERSIST (Xiaomi device mode) - a transaction committed before the snapshot survives the boot`() =
      committedSurvives(JOURNAL_PERSIST)

  @Test
  fun `DELETE - a transaction open at the snapshot is rolled back by the boot`() =
      openTransactionRollsBack(JOURNAL_DELETE)

  @Test
  fun `TRUNCATE - a transaction open at the snapshot is rolled back by the boot`() =
      openTransactionRollsBack(JOURNAL_TRUNCATE)

  @Test
  fun `PERSIST (Xiaomi device mode) - a transaction open at the snapshot is rolled back by the boot`() =
      openTransactionRollsBack(JOURNAL_PERSIST)

  private fun committedSurvives(mode: String) {
    val live = newDirectory()
    val driver = open(live, mode)
    val inEffect = journalMode(driver)
    insertRows(driver, COMMITTED_ROWS, firstId = 1)

    val idleJournal = journalOf(live)
    val snapshot = snapshot(live)
    val booted = open(snapshot, mode)

    println("JOURNAL_MODE_PROOF committed mode=$mode inEffect=$inEffect idleJournal=$idleJournal")
    assertEquals(mode.lowercase(), inEffect)
    assertEquals(COMMITTED_ROWS, rowCount(booted))
    assertEquals("ok", integrity(booted))
  }

  private fun openTransactionRollsBack(mode: String) {
    val live = newDirectory()
    // A tiny page cache pushes the uncommitted pages out to the main file, as a large transaction
    // does; otherwise that file is untouched and the rollback would prove nothing.
    val driver = open(live, mode, cachePages = SMALL_CACHE_PAGES)
    val inEffect = journalMode(driver)
    insertRows(driver, COMMITTED_ROWS, firstId = 1)
    val committedSize = databaseOf(live).length()

    driver.newTransaction()
    insertRows(driver, OPEN_ROWS, firstId = FIRST_OPEN_ID)
    val hotJournal = journalOf(live)
    val spilledSize = databaseOf(live).length()

    val snapshot = snapshot(live)
    val booted = open(snapshot, mode)

    println(
        "JOURNAL_MODE_PROOF open-transaction mode=$mode inEffect=$inEffect " +
            "hotJournal=$hotJournal committedDb=$committedSize spilledDb=$spilledSize " +
            "journalAfterBoot=${journalOf(snapshot)}"
    )
    assertEquals(mode.lowercase(), inEffect)
    assertTrue(hotJournal.startsWith("present"), "no hot journal on disk: $hotJournal")
    assertTrue(spilledSize > committedSize, "the open transaction never reached the database file")
    assertEquals(COMMITTED_ROWS, rowCount(booted))
    assertEquals("ok", integrity(booted))
    assertFalse(hasRow(booted, FIRST_OPEN_ID), "an uncommitted row survived the boot")
  }

  private fun newDirectory(): File =
      Files.createTempDirectory("journal-mode-").toFile().also(directories::add)

  /** Everything the process wrote, copied as it lies on disk: no close, no checkpoint. */
  private fun snapshot(live: File): File =
      newDirectory().also {
        live.copyRecursively(it, overwrite = true)
        println("JOURNAL_MODE_PROOF snapshot files=${it.list().orEmpty().sorted()}")
      }

  private fun open(directory: File, mode: String?, cachePages: Int? = null): SqlDriver {
    val properties =
        Properties().apply {
          mode?.let { setProperty("journal_mode", it) }
          cachePages?.let { setProperty("cache_size", it.toString()) }
        }
    val driver =
        JdbcSqliteDriver(
            "jdbc:sqlite:${databaseOf(directory).path}",
            properties,
            TallybookDatabase.Schema,
        )
    drivers += driver
    driver.execute(
        null,
        "CREATE TABLE IF NOT EXISTS proof (id INTEGER PRIMARY KEY, payload BLOB NOT NULL)",
        0,
    )
    return driver
  }

  private fun databaseOf(directory: File): File = File(directory, "tallybook-proof.db")

  private fun journalOf(directory: File): String {
    val journal = File(databaseOf(directory).path + "-journal")
    return if (journal.exists()) "present(${journal.length()}B)" else "absent"
  }

  private fun insertRows(driver: SqlDriver, count: Int, firstId: Int) {
    driver.execute(
        null,
        "WITH RECURSIVE n(i) AS (SELECT $firstId UNION ALL SELECT i + 1 FROM n " +
            "WHERE i < ${firstId + count - 1}) " +
            "INSERT INTO proof (id, payload) SELECT i, zeroblob($PAYLOAD_BYTES) FROM n",
        0,
    )
  }

  private fun journalMode(driver: SqlDriver): String = text(driver, "PRAGMA journal_mode")

  private fun integrity(driver: SqlDriver): String = text(driver, "PRAGMA integrity_check")

  private fun rowCount(driver: SqlDriver): Int = text(driver, "SELECT COUNT(*) FROM proof").toInt()

  private fun hasRow(driver: SqlDriver, id: Int): Boolean =
      text(driver, "SELECT COUNT(*) FROM proof WHERE id = $id") == "1"

  private fun text(driver: SqlDriver, sql: String): String =
      driver
          .executeQuery(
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
    const val JOURNAL_DELETE = "DELETE"
    const val JOURNAL_TRUNCATE = "TRUNCATE"
    const val JOURNAL_PERSIST = "PERSIST"
    const val COMMITTED_ROWS = 10
    const val OPEN_ROWS = 400
    const val FIRST_OPEN_ID = 1_000
    const val SMALL_CACHE_PAGES = 8
    const val PAYLOAD_BYTES = 4_000
  }
}
