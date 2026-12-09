package com.kurobello.tallybook.core.database

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import java.util.Properties
import kotlinx.coroutines.CancellationException
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toOkioPath

/**
 * Fails every use after [close], like the Android and iOS drivers do; the JDBC driver would quietly
 * open a fresh connection to the same file instead.
 */
internal class ClosableSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
  var isClosed = false
    private set

  var isDead = false
    private set

  /** The process that owns the driver was killed: every later use is cancelled, not served. */
  fun die() {
    isDead = true
  }

  override fun execute(
      identifier: Int?,
      sql: String,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
  ): QueryResult<Long> {
    checkOpen()
    return delegate.execute(identifier, sql, parameters, binders)
  }

  override fun <R> executeQuery(
      identifier: Int?,
      sql: String,
      mapper: (SqlCursor) -> QueryResult<R>,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
  ): QueryResult<R> {
    checkOpen()
    return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
  }

  override fun newTransaction(): QueryResult<Transacter.Transaction> {
    checkOpen()
    return delegate.newTransaction()
  }

  override fun close() {
    isClosed = true
    delegate.close()
  }

  private fun checkOpen() {
    if (isDead) throw CancellationException("The process was killed")
    check(!isClosed) { "The driver is closed" }
  }
}

/** One real database file per dataset in [directory], with every created driver recorded. */
internal class FileDatabaseDriverFactory(private val directory: File) : DatabaseDriverFactory {
  private val created = mutableListOf<Pair<Dataset, ClosableSqlDriver>>()

  val drivers: List<ClosableSqlDriver>
    get() = created.map { it.second }

  private var isDead = false

  /**
   * A killed process answers nothing after the kill instant, so a write still in flight neither
   * lands nor is acknowledged: the files a snapshot took are the only durable state.
   */
  fun die() {
    isDead = true
    created.forEach { it.second.die() }
  }

  fun driversOf(dataset: Dataset): List<ClosableSqlDriver> =
      created.filter { it.first == dataset }.map { it.second }

  fun fileOf(dataset: Dataset): File = File(directory, "tallybook-${dataset.id}.db")

  override fun createDriver(dataset: Dataset): SqlDriver {
    if (isDead) throw CancellationException("The process was killed")
    val driver =
        ClosableSqlDriver(
            JdbcSqliteDriver(
                "jdbc:sqlite:${fileOf(dataset).path}",
                Properties(),
                TallybookDatabase.Schema,
            )
        )
    created += dataset to driver
    return driver
  }

  val deleted = mutableListOf<Dataset>()
  var failDeletes = false

  /** Only the delete of this dataset fails. */
  var failDeletesOf: Dataset? = null

  override fun exists(dataset: Dataset): Boolean = fileOf(dataset).exists()

  override fun googleDatasetIds(): List<DatasetId> =
      directory.listFiles().orEmpty().mapNotNull { googleDatasetIdOf(it.name) }

  override fun deleteDatabase(dataset: Dataset) {
    if (failDeletes || dataset == failDeletesOf) throw IOException("The file cannot be removed")
    deleted += dataset
    deleteDatabaseFiles(FileSystem.SYSTEM, fileOf(dataset).toOkioPath())
  }
}
