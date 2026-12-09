package com.kurobello.tallybook.core.data.dataset

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.seedReferences
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class GuestUserDataTest {
  private val seed = ChangeStamp.SEED.value
  private val stamp = "0001700000000-0000-0000000000000001"

  @Test
  fun `a fresh dataset with seeded categories and default cash cuentas has no user data`() =
      runTest {
        withDatabase { _, database -> assertEquals(DataOutcome.Success(false), hasData(database)) }
      }

  @Test
  fun `an empty database has no user data`() = runTest {
    withDatabase(seeded = false) { _, database ->
      assertEquals(DataOutcome.Success(false), hasData(database))
    }
  }

  @Test
  fun `rows still stamped SEED are not user data whichever predefined row they are`() = runTest {
    withDatabase { driver, database ->
      driver.exec(
          "INSERT INTO dataset_preference(id, moneda_principal, updated_at) VALUES (1, 'COP', '$seed')"
      )

      assertEquals(DataOutcome.Success(false), hasData(database))
    }
  }

  @Test
  fun `editing a seeded categoria counts`() = runTest {
    withDatabase { driver, database ->
      driver.exec("UPDATE categoria SET updated_at = '$stamp', oculta = 1 WHERE origen = 'sistema'")

      assertEquals(DataOutcome.Success(true), hasData(database))
    }
  }

  @Test
  fun `editing the default cash cuenta counts`() = runTest {
    withDatabase { driver, database ->
      driver.exec(
          "UPDATE cuenta SET updated_at = '$stamp', nombre = 'Wallet' " +
              "WHERE id = 'cuenta_efectivo_cop'"
      )

      assertEquals(DataOutcome.Success(true), hasData(database))
    }
  }

  @Test
  fun `changing the primary currency counts`() = runTest {
    withDatabase { driver, database ->
      driver.exec(
          "INSERT INTO dataset_preference(id, moneda_principal, updated_at) VALUES (1, 'USD', '$stamp')"
      )

      assertEquals(DataOutcome.Success(true), hasData(database))
    }
  }

  @Test
  fun `each table counts live or tombstoned`() = runTest {
    val rows = rowsByTable()
    rows.forEach { (table, insert) ->
      listOf(false, true).forEach { tombstoned ->
        withDatabase { driver, database ->
          driver.exec(insert)
          if (tombstoned) driver.exec("UPDATE $table SET deleted_at = updated_at")

          assertEquals(
              DataOutcome.Success(true),
              hasData(database),
              "$table tombstoned=$tombstoned",
          )
        }
      }
    }
  }

  @Test
  fun `a migrated custom categoria stamped SEED counts`() = runTest {
    withDatabase { driver, database ->
      driver.exec(
          "INSERT INTO categoria(id, nombre, icono, color, origen, updated_at) " +
              "VALUES ('legacy-custom', 'Legacy', 'tag', 'neutral', 'usuario', '$seed')"
      )

      assertEquals(DataOutcome.Success(true), hasData(database))
    }
  }

  @Test
  fun `a cuenta other than a default cash cuenta counts whatever its type`() = runTest {
    listOf(
            Triple("cuenta-cash", "EFECTIVO", "COP"),
            Triple("cuenta-bank", "BANCO", "COP"),
            // The default id names its own currency, so it does not make another currency's cuenta
            // predefined.
            Triple("cuenta_efectivo_cop", "EFECTIVO", "USD"),
        )
        .forEach { (id, tipo, moneda) ->
          withDatabase(seeded = false) { driver, database ->
            driver.exec(
                "INSERT INTO cuenta(id, nombre, tipo, moneda, color, created_at, updated_at) " +
                    "VALUES ('$id', 'Cuenta', '$tipo', '$moneda', 'neutral', '$stamp', '$seed')"
            )

            assertEquals(DataOutcome.Success(true), hasData(database), id)
          }
        }
  }

  @Test
  fun `a failing read is a failure reported under its operation`() = runTest {
    val reported = mutableListOf<DataOperation>()
    val reporter =
        object : DataFailureReporter {
          override fun onWrite(operation: DataOperation) = Unit

          override fun onFailure(operation: DataOperation, cause: Throwable) {
            reported += operation
          }
        }
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    // No schema: the query cannot be prepared.
    try {
      val outcome =
          TallybookDatabase(driver).hasUserData(StandardTestDispatcher(testScheduler), reporter)

      assertEquals(true, outcome is DataOutcome.Failure)
      assertEquals(listOf(DataOperation.DATASET_HAS_USER_DATA), reported)
    } finally {
      driver.close()
    }
  }

  private fun rowsByTable(): Map<String, String> =
      mapOf(
          "movimiento" to
              "INSERT INTO movimiento(id, tipo, monto_minor, fecha, categoria_id, cuenta_id, medio_pago, updated_at) " +
                  "VALUES ('m', 'GASTO', 100, '2026-01-01', 'cat_otros', 'cuenta_efectivo_cop', 'EFECTIVO', '$stamp')",
          "transferencia" to
              "INSERT INTO transferencia(id, cuenta_origen_id, cuenta_destino_id, monto_origen_minor, monto_destino_minor, fecha, created_at, updated_at) " +
                  "VALUES ('t', 'cuenta_efectivo_cop', 'cuenta_efectivo_usd', 1, 1, '2026-01-01', '$stamp', '$stamp')",
          "recurrencia" to
              "INSERT INTO recurrencia(id, tipo, monto_minor, categoria_id, cuenta_id, medio_pago, frecuencia, fecha_ancla, proxima_fecha, created_at, updated_at) " +
                  "VALUES ('r', 'GASTO', 1, 'cat_otros', 'cuenta_efectivo_cop', 'EFECTIVO', 'MENSUAL', '2026-01-01', '2026-02-01', '$stamp', '$stamp')",
          "presupuesto" to
              "INSERT INTO presupuesto(id, categoria_id, moneda, monto_minor, created_at, updated_at) " +
                  "VALUES ('p', 'cat_otros', 'COP', 1, '$stamp', '$stamp')",
          "etiqueta" to
              "INSERT INTO etiqueta(id, nombre, created_at, updated_at) VALUES ('e', 'Tag', '$stamp', '$stamp')",
          "correccion_frase" to
              "INSERT INTO correccion_frase(id, origen, palabras, campo, created_at, updated_at) " +
                  "VALUES ('c', 'voz', 'words', 'monto', '$stamp', '$stamp')",
          "categoria" to
              "INSERT INTO categoria(id, nombre, icono, color, origen, updated_at) " +
                  "VALUES ('custom', 'Custom', 'tag', 'neutral', 'usuario', '$stamp')",
          "cuenta" to
              "INSERT INTO cuenta(id, nombre, tipo, moneda, color, created_at, updated_at) " +
                  "VALUES ('cuenta-bank', 'Bank', 'BANCO', 'COP', 'neutral', '$stamp', '$stamp')",
      )

  private suspend fun TestScope.hasData(database: TallybookDatabase): DataOutcome<Boolean> =
      database.hasUserData(StandardTestDispatcher(testScheduler))

  private suspend fun TestScope.withDatabase(
      seeded: Boolean = true,
      block: suspend (SqlDriver, TallybookDatabase) -> Unit,
  ) {
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    TallybookDatabase.Schema.create(driver)
    try {
      val database = TallybookDatabase(driver)
      if (seeded) database.seedReferences()
      block(driver, database)
    } finally {
      driver.close()
    }
  }

  private fun SqlDriver.exec(sql: String) {
    execute(null, sql, 0)
  }
}
