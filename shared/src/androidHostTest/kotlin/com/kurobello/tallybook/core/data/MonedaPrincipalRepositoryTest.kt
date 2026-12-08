package com.kurobello.tallybook.core.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class MonedaPrincipalRepositoryTest {

  @Test
  fun `the value is null until it is initialized`() = runTest {
    withStorage { _, repository, _, _ ->
      assertEquals(DataOutcome.Success(null), repository.monedaPrincipal.first())
    }
  }

  @Test
  fun `initialize stores the value under the seed stamp without issuing a stamp`() = runTest {
    withStorage { driver, repository, _, changeClock ->
      assertEquals(DataOutcome.Success(Unit), repository.initialize { Moneda.USD })

      assertEquals(DataOutcome.Success(Moneda.USD), repository.monedaPrincipal.first())
      assertEquals(
          listOf("USD ${ChangeStamp.SEED.value}"),
          driver.rows("SELECT moneda_principal || ' ' || updated_at FROM dataset_preference"),
      )
      assertEquals(0, changeClock.issuedStamps.size)
    }
  }

  @Test
  fun `initialize keeps an existing row and does not ask for the initial value`() = runTest {
    withStorage { _, repository, _, changeClock ->
      repository.initialize { Moneda.USD }
      repository.set(Moneda.CLP)
      var asked = false

      assertEquals(
          DataOutcome.Success(Unit),
          repository.initialize {
            asked = true
            Moneda.COP
          },
      )

      assertFalse(asked)
      assertEquals(DataOutcome.Success(Moneda.CLP), repository.monedaPrincipal.first())
      assertEquals(1, changeClock.issuedStamps.size)
    }
  }

  @Test
  fun `set stamps with the next stamp and raises the max change stamp`() = runTest {
    withStorage { driver, repository, database, changeClock ->
      repository.initialize { Moneda.COP }
      val before = database.changeStampQueries.selectMaxChangeStamp().executeAsOne().max_stamp

      assertEquals(DataOutcome.Success(Unit), repository.set(Moneda.USD))

      val stamp = changeClock.issuedStamps.single().value
      assertEquals(ChangeStamp.SEED.value, before)
      assertEquals(
          stamp,
          database.changeStampQueries.selectMaxChangeStamp().executeAsOne().max_stamp,
      )
      assertEquals(
          listOf("USD $stamp"),
          driver.rows("SELECT moneda_principal || ' ' || updated_at FROM dataset_preference"),
      )
      assertEquals(DataOutcome.Success(Moneda.USD), repository.monedaPrincipal.first())
    }
  }

  @Test
  fun `setting the stored value writes nothing and issues no stamp`() = runTest {
    withStorage { driver, repository, _, changeClock ->
      repository.initialize { Moneda.COP }

      assertEquals(DataOutcome.Success(Unit), repository.set(Moneda.COP))

      assertEquals(0, changeClock.issuedStamps.size)
      assertEquals(
          listOf(ChangeStamp.SEED.value),
          driver.rows("SELECT updated_at FROM dataset_preference"),
      )
    }
  }

  @Test
  fun `set before initialize stores the value under a new stamp`() = runTest {
    withStorage { driver, repository, _, changeClock ->
      assertEquals(DataOutcome.Success(Unit), repository.set(Moneda.MXN))

      assertEquals(
          listOf("MXN ${changeClock.issuedStamps.single().value}"),
          driver.rows("SELECT moneda_principal || ' ' || updated_at FROM dataset_preference"),
      )
    }
  }

  @Test
  fun `an unknown stored code fails and is reported without the stored value`() = runTest {
    val reporter = RecordingReporter()
    withStorage(reporter) { driver, repository, _, _ ->
      driver.execute(
          null,
          "INSERT INTO dataset_preference(id, moneda_principal, updated_at) " +
              "VALUES (1, 'XYZ', '${ChangeStamp.SEED.value}')",
          0,
      )

      val outcome = repository.monedaPrincipal.first()

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      val failure = reporter.failures.single()
      assertEquals(DataOperation.MONEDA_PRINCIPAL_OBSERVE, failure.first)
      assertFalse(failure.second.message.orEmpty().contains("XYZ"))
    }
  }

  @Test
  fun `a failing write is a local failure`() = runTest {
    withStorage { driver, repository, _, _ ->
      repository.initialize { Moneda.COP }
      driver.execute(null, "DROP TABLE dataset_preference", 0)

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(repository.set(Moneda.USD)).error)
    }
  }

  @Test
  fun `the row id is constrained to one`() = runTest {
    withStorage { driver, _, _, _ ->
      assertFailsWith<Exception> {
        driver.execute(
            null,
            "INSERT INTO dataset_preference(id, moneda_principal, updated_at) " +
                "VALUES (2, 'COP', '${ChangeStamp.SEED.value}')",
            0,
        )
      }
    }
  }

  private class RecordingReporter : DataFailureReporter {
    val failures = mutableListOf<Pair<DataOperation, Throwable>>()

    override fun onWrite(operation: DataOperation) = Unit

    override fun onFailure(operation: DataOperation, cause: Throwable) {
      failures += operation to cause
    }
  }

  private suspend fun TestScope.withStorage(
      failures: DataFailureReporter = DataFailureReporter.None,
      block:
          suspend (
              SqlDriver,
              MonedaPrincipalRepository,
              TallybookDatabase,
              TestChangeClock,
          ) -> Unit,
  ) {
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    TallybookDatabase.Schema.create(driver)
    try {
      val database = TallybookDatabase(driver)
      val changeClock = TestChangeClock()
      val repository =
          MonedaPrincipalRepositoryImpl(
              database = database,
              dispatcher = StandardTestDispatcher(testScheduler),
              changeClock = changeClock,
              failures = failures,
          )
      block(driver, repository, database, changeClock)
    } finally {
      driver.close()
    }
  }

  private fun SqlDriver.rows(sql: String): List<String> =
      executeQuery(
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
}
