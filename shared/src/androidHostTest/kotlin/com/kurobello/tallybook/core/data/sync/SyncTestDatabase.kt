package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.sync.AggregateKey
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers

/** A file-backed database that can be closed and reopened, as a process restart would. */
internal class SyncTestDatabase(private val file: File) : AutoCloseable {
  private var driver: JdbcSqliteDriver? = null

  var database: TallybookDatabase = open()
    private set

  val store: SyncStateStore
    get() = SyncStateStore(database, Dispatchers.Unconfined)

  private fun open(): TallybookDatabase {
    val fresh = !file.exists()
    val opened = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    if (fresh) TallybookDatabase.Schema.create(opened)
    driver = opened
    return TallybookDatabase(opened)
  }

  fun reopen() {
    close()
    database = open()
  }

  fun execute(sql: String) {
    checkNotNull(driver).execute(null, sql, 0)
  }

  fun strings(sql: String): List<String> =
      checkNotNull(driver)
          .executeQuery(
              null,
              sql,
              { cursor ->
                val rows = mutableListOf<String>()
                while (cursor.next().value) rows += requireNotNull(cursor.getString(0))
                QueryResult.Value(rows)
              },
              0,
          )
          .value

  fun outbox(): Set<AggregateKey> =
      database.syncQueries
          .selectOutboxKeys()
          .executeAsList()
          .map { AggregateKey(it.table_name, it.row_id) }
          .toSet()

  fun clearOutbox() = database.syncQueries.deleteAllOutbox()

  override fun close() {
    driver?.close()
    driver = null
  }
}

internal fun withSyncDatabase(block: (SyncTestDatabase) -> Unit) {
  val directory = Files.createTempDirectory("tallybook-sync").toFile()
  try {
    SyncTestDatabase(directory.resolve("sync.db")).use(block)
  } finally {
    directory.deleteRecursively()
  }
}
