package com.kurobello.tallybook.core.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.voice.UnavailableVoiceDictation
import com.kurobello.tallybook.core.data.voice.VoiceDictation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.InMemoryDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Frecuencia
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.Transferencia
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.di.DispatcherQualifier
import com.kurobello.tallybook.di.appModules
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class DataFailureReportingTest {

  @Test
  fun `a failed movimiento insert reports movimiento create once`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).let { driver ->
      val database = createSchemaWithReferences(driver)
      val failures = RecordingFailureReporter()
      val repository =
          MovimientoRepositoryImpl(
              database = database,
              dispatcher = StandardTestDispatcher(testScheduler),
              changeClock = TestChangeClock(),
              failures = failures,
          )
      driver.close()

      val outcome = repository.insert(movimiento())

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(
          listOf(
              Reported.Write(DataOperation.MOVIMIENTO_CREATE),
              Reported.Failure(DataOperation.MOVIMIENTO_CREATE),
          ),
          failures.events,
      )
    }
  }

  @Test
  fun `a cancelled operation is not reported`() = runTest {
    val failures = RecordingFailureReporter()

    assertFailsWith<CancellationException> {
      runLocalDataOperation<Unit>(
          StandardTestDispatcher(testScheduler),
          failures,
          DataOperation.MOVIMIENTO_DELETE,
      ) {
        throw CancellationException("cancelled")
      }
    }
    assertFailsWith<CancellationException> {
      flow<Int> { throw CancellationException("cancelled") }
          .asLocalDataOutcome(failures, DataOperation.MOVIMIENTO_OBSERVE_RECENT)
          .first()
    }

    assertEquals<List<Reported>>(
        listOf(Reported.Write(DataOperation.MOVIMIENTO_DELETE)),
        failures.events,
    )
  }

  @Test
  fun `a failing observe flow reports its read operation`() = runTest {
    val failures = RecordingFailureReporter()

    val outcome =
        flow<Int> { error("boom") }
            .asLocalDataOutcome(failures, DataOperation.CATEGORIA_OBSERVE_ALL)
            .first()

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals<List<Reported>>(
        listOf(Reported.Failure(DataOperation.CATEGORIA_OBSERVE_ALL)),
        failures.events,
    )
  }

  @Test
  fun `a successful read reports nothing`() = runTest {
    val failures = RecordingFailureReporter()

    runLocalDataOperation(
        StandardTestDispatcher(testScheduler),
        failures,
        DataOperation.MOVIMIENTO_GET_ALL,
    ) {
      1
    }

    assertEquals(emptyList(), failures.events)
  }

  @Test
  fun `koin wires one reporter into every repository`() = runTest {
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    val directory = createTempDirectory("tallybook-failures-")
    TallybookDatabase.Schema.create(driver)
    val failures = RecordingFailureReporter()
    val testModule = module {
      single<DatabaseDriverFactory> { InMemoryDatabaseDriverFactory(driver) }
      single<PreferencesPathProvider> { FailuresPathProvider(directory.toString()) }
      single<DeviceLocaleProvider> { FailuresDeviceLocaleProvider() }
      single<VoiceDictation> { UnavailableVoiceDictation }
      single<DataFailureReporter> { failures }
      // The real bootstrapper would seed through the repositories under test.
      single {
        ActiveDatasetController(getKoin(), get(named(DispatcherQualifier.IO))) {
          DataOutcome.Success(Unit)
        }
      }
    }
    val application = koinApplication {
      allowOverride(true)
      modules(appModules + testModule)
    }

    try {
      val scope =
          assertIs<DataOutcome.Success<DatasetSession>>(
                  runBlocking {
                    application.koin
                        .get<ActiveDatasetController>()
                        .open(Dataset.Guest, DatasetAccess.Linked)
                  }
              )
              .data
              .scope
      val movimientos = scope.get<MovimientoRepository>()
      val transferencias = scope.get<TransferenciaRepository>()
      val recurrencias = scope.get<RecurrenciaRepository>()
      driver.close()

      movimientos.insert(movimiento())
      transferencias.insert(transferencia())
      recurrencias.create(movimiento(), Frecuencia.MENSUAL, LocalDate(2026, 9, 5))

      assertEquals(
          listOf(
              DataOperation.MOVIMIENTO_CREATE,
              DataOperation.TRANSFERENCIA_CREATE,
              DataOperation.RECURRENCIA_CREATE,
          ),
          failures.events.filterIsInstance<Reported.Failure>().map { it.operation },
      )
    } finally {
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
      directory.toFile().deleteRecursively()
    }
  }

  private fun movimiento() =
      Movimiento(
          id = "m-1",
          tipo = TipoMovimiento.GASTO,
          monto = Money(500, Moneda.COP),
          fecha = LocalDate(2026, 9, 5),
          categoriaId = "cat_comida",
          titulo = null,
          descripcion = null,
          createdAt = Instant.parse("2026-09-05T12:00:00Z"),
          cuentaId = Cuenta.defaultCashId(Moneda.COP),
          medio = MedioPago.EFECTIVO,
          etiquetaIds = emptyList(),
      )

  private fun transferencia() =
      Transferencia(
          id = "t-1",
          cuentaOrigenId = "a",
          cuentaDestinoId = "b",
          montoOrigen = Money(100, Moneda.COP),
          montoDestino = Money(100, Moneda.COP),
          fecha = LocalDate(2026, 9, 5),
          descripcion = null,
          createdAt = Instant.parse("2026-09-05T12:00:00Z"),
      )
}

private sealed interface Reported {
  val operation: DataOperation

  data class Write(override val operation: DataOperation) : Reported

  data class Failure(override val operation: DataOperation) : Reported
}

private class RecordingFailureReporter : DataFailureReporter {
  val events = mutableListOf<Reported>()

  override fun onWrite(operation: DataOperation) {
    events += Reported.Write(operation)
  }

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    events += Reported.Failure(operation)
  }
}

private class FailuresDeviceLocaleProvider : DeviceLocaleProvider {
  override fun currentLanguageTag(): String = "es-CO"
}

private class FailuresPathProvider(private val directory: String) : PreferencesPathProvider {
  override fun path(file: PreferencesFile): String = "$directory/${file.fileName}"
}
