package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

internal const val OWN_NODE = "0123456789abcdef"
internal const val FOREIGN_NODE = "fedcba9876543210"

/** An installation that no longer exists: what an Auto Backup restore leaves on guest rows. */
internal const val OLD_NODE = "00000000000000bb"
internal val SEED_STAMP: String = ChangeStamp.SEED.value

private const val BASE_MILLIS = 1_767_261_600_000

internal fun ownStamp(offset: Int): String = ChangeStamp.of(BASE_MILLIS + offset, 0, OWN_NODE).value

internal fun foreignStamp(offset: Int): String =
    ChangeStamp.of(BASE_MILLIS + offset, 0, FOREIGN_NODE).value

internal fun oldStamp(offset: Int): String = ChangeStamp.of(BASE_MILLIS + offset, 0, OLD_NODE).value

internal fun etiquetaLink(movimientoId: String, etiquetaId: String, posicion: Long) =
    MovimientoEtiquetaRow(movimientoId, etiquetaId, posicion)

internal fun movimientoAggregate(
    id: String,
    stamp: String,
    deleted: String? = null,
    descripcion: String? = null,
    children: List<MovimientoEtiquetaRow> = emptyList(),
): SyncAggregate =
    SyncAggregate.of(
        MovimientoRow(
            id = id,
            tipo = "GASTO",
            montoMinor = 1_000,
            fecha = "2026-01-01",
            descripcion = descripcion,
            createdAt = "2026-01-01T00:00:00Z",
            titulo = null,
            categoriaId = "cat-a",
            cuentaId = "cue-a",
            medioPago = "EFECTIVO",
            recurrenciaId = null,
            updatedAt = stamp,
            deletedAt = deleted,
        ),
        children,
    )

internal fun categoriaAggregate(
    id: String,
    stamp: String,
    origen: String = "usuario",
    nombre: String = id,
): SyncAggregate =
    SyncAggregate.of(
        CategoriaRow(
            id = id,
            nombre = nombre,
            padreId = null,
            icono = "utensils",
            color = "emerald",
            descripcion = null,
            origen = origen,
            oculta = 0,
            updatedAt = stamp,
            deletedAt = null,
        )
    )

internal fun cuentaAggregate(id: String, stamp: String): SyncAggregate =
    SyncAggregate.of(
        CuentaRow(
            id = id,
            nombre = id,
            tipo = "EFECTIVO",
            moneda = "COP",
            saldoInicialMinor = 0,
            diaCorte = null,
            color = "emerald",
            archivada = 0,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = null,
        )
    )

/** Runs a hook once, right after the first read of the movimiento table. */
private val movimientoRead = Regex("""FROM movimiento\s""")

private class HookedDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
  var afterMovimientoRead: (() -> Unit)? = null

  override fun <R> executeQuery(
      identifier: Int?,
      sql: String,
      mapper: (SqlCursor) -> QueryResult<R>,
      parameters: Int,
      binders: (SqlPreparedStatement.() -> Unit)?,
  ): QueryResult<R> {
    val result = delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    if (movimientoRead.containsMatchIn(sql)) {
      afterMovimientoRead?.also { afterMovimientoRead = null }?.invoke()
    }
    return result
  }
}

private fun openWal(file: File): JdbcSqliteDriver =
    JdbcSqliteDriver(
        "jdbc:sqlite:${file.absolutePath}",
        Properties().apply { put("journal_mode", "WAL") },
    )

/**
 * A file-backed WAL database whose [store] runs for [OWN_NODE]; [create] is `false` for a file that
 * already holds the schema, such as a dataset's database after a transition.
 */
internal class SyncLocalStoreFixture(private val file: File, create: Boolean = true) :
    AutoCloseable {
  private val raw = openWal(file).also { if (create) TallybookDatabase.Schema.create(it) }
  private val driver = HookedDriver(raw)
  private val writers = mutableListOf<SqlDriver>()

  val database = TallybookDatabase(driver)
  val stateStore = SyncStateStore(database, Dispatchers.Unconfined)
  val store = SyncLocalStore(database, stateStore, Dispatchers.Unconfined, OWN_NODE)

  fun write(vararg aggregates: SyncAggregate) = aggregates.forEach {
    database.upsertAggregateRaw(it)
  }

  fun outbox(): Set<AggregateKey> = stateStore.outboxKeys().toSet()

  fun clearOutbox() = database.syncQueries.deleteAllOutbox()

  fun journalMode(): String =
      raw.executeQuery(
              null,
              "PRAGMA journal_mode",
              { cursor ->
                cursor.next()
                QueryResult.Value(requireNotNull(cursor.getString(0)))
              },
              0,
          )
          .value

  fun maxStamp(): ChangeStamp? =
      database.changeStampQueries
          .selectMaxChangeStamp()
          .executeAsOne()
          .max_stamp
          ?.let(ChangeStamp::parse)

  /** `table:id` to stored stamp, for every root row. */
  fun stamps(): Map<String, String> =
      database.selectAllAggregates().associate {
        "${it.key.table}:${it.key.id}" to it.root.updatedAt
      }

  /** A second connection to the same file, as another process would hold. */
  fun openWriter(): TallybookDatabase {
    val writer = openWal(file)
    writers += writer
    return TallybookDatabase(writer)
  }

  fun afterFirstMovimientoRead(hook: () -> Unit) {
    driver.afterMovimientoRead = hook
  }

  override fun close() {
    writers.forEach { it.close() }
    driver.close()
  }
}

internal fun withLocalStore(block: suspend (SyncLocalStoreFixture) -> Unit) {
  val directory = Files.createTempDirectory("tallybook-local-store").toFile()
  try {
    SyncLocalStoreFixture(directory.resolve("local.db")).use { runBlocking { block(it) } }
  } finally {
    directory.deleteRecursively()
  }
}
