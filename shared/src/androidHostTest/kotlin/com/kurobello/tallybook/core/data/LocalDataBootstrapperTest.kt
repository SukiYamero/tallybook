package com.kurobello.tallybook.core.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.Transferencia
import com.kurobello.tallybook.core.model.map
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import okio.IOException

class LocalDataBootstrapperTest {

  @Test
  fun `initialize stores the initial currency before seeding categories`() = runTest {
    val events = mutableListOf<String>()
    val monedas = recordingMonedas(events)
    val categoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit), events)
    var resolvedResourceCount = 0
    val bootstrapper =
        bootstrapper(
            monedaPrincipal = monedas,
            initialMoneda = { Moneda.USD },
            categoriaRepository = categoriaRepository,
            categorySeedProvider =
                CategorySeedProvider { resource ->
                  resolvedResourceCount += 1
                  resource.key
                },
        )

    assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())
    assertEquals(listOf(Moneda.USD), monedas.initialValues)
    assertEquals(listOf("moneda", "seed"), events)
    assertEquals(1, categoriaRepository.seedCalls)
    assertEquals(59, categoriaRepository.seededCategorias.single().size)
    assertEquals(59, resolvedResourceCount)
  }

  @Test
  fun `initialize stops before category seeding when the currency initialization fails`() =
      runTest {
        val failure = DataOutcome.Failure(DataError.Local(IllegalStateException("currency failed")))
        val categoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit))
        val bootstrapper =
            bootstrapper(
                monedaPrincipal = FakeMonedaPrincipalRepository(onInitialize = { failure }),
                categoriaRepository = categoriaRepository,
            )

        assertEquals(failure, bootstrapper.initialize())
        assertEquals(0, categoriaRepository.seedCalls)
      }

  @Test
  fun `initialize fails instead of throwing when reading the initial currency fails`() = runTest {
    val categoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit))
    val bootstrapper =
        bootstrapper(
            monedaPrincipal = FakeMonedaPrincipalRepository(),
            initialMoneda = { throw IOException("legacy store unreadable") },
            categoriaRepository = categoriaRepository,
        )

    val outcome = bootstrapper.initialize()

    assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(0, categoriaRepository.seedCalls)
  }

  @Test
  fun `initialize removes the legacy currency after storing the dataset currency`() = runTest {
    val events = mutableListOf<String>()
    val bootstrapper =
        bootstrapper(
            monedaPrincipal = recordingMonedas(events),
            removeLegacyMoneda = { events += "removeLegacy" },
            categoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit), events),
        )

    assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())
    assertEquals(listOf("moneda", "removeLegacy", "seed"), events)
  }

  @Test
  fun `initialize keeps the legacy currency when the dataset currency is not stored`() = runTest {
    val failure = DataOutcome.Failure(DataError.Local(IllegalStateException("currency failed")))
    var removals = 0
    val bootstrapper =
        bootstrapper(
            monedaPrincipal = FakeMonedaPrincipalRepository(onInitialize = { failure }),
            removeLegacyMoneda = { removals += 1 },
        )

    assertEquals(failure, bootstrapper.initialize())
    assertEquals(0, removals)
  }

  @Test
  fun `a failed legacy removal is reported without failing startup and retried next time`() =
      runTest {
        val reporter = RecordingFailureReporter()
        val error = IOException("legacy store unwritable")
        var removals = 0
        val categoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit))
        val bootstrapper =
            bootstrapper(
                monedaPrincipal = FakeMonedaPrincipalRepository(),
                removeLegacyMoneda = {
                  removals += 1
                  if (removals == 1) throw error
                },
                failures = reporter,
                categoriaRepository = categoriaRepository,
            )

        assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())
        assertEquals(
            listOf<Pair<DataOperation, Throwable>>(
                DataOperation.PREFERENCES_REMOVE_LEGACY_MONEDA_PRINCIPAL to error
            ),
            reporter.failures,
        )
        assertEquals(1, categoriaRepository.seedCalls)

        assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())
        assertEquals(2, removals)
        assertEquals(1, reporter.failures.size)
      }

  @Test
  fun `initialize returns a category seed failure`() = runTest {
    val failure = DataOutcome.Failure(DataError.Local(IllegalStateException("categories failed")))
    val categoriaRepository = FakeCategoriaRepository(failure)
    val changeClock = TestChangeClock()
    val seededCuentas = mutableListOf<Cuenta>()
    val bootstrapper =
        bootstrapper(
            categoriaRepository = categoriaRepository,
            changeClock = changeClock,
            seedDefaultCuenta = { cuenta ->
              seededCuentas += cuenta
              DataOutcome.Success(Unit)
            },
        )

    assertEquals(failure, bootstrapper.initialize())
    assertEquals(1, categoriaRepository.seedCalls)
    assertEquals(emptyList(), seededCuentas)
    assertEquals(0, changeClock.prepareCalls)
  }

  @Test
  fun `initialize returns a cash cuenta seed failure before preparing the clock`() = runTest {
    val failure = DataOutcome.Failure(DataError.Local(IllegalStateException("cuenta failed")))
    val changeClock = TestChangeClock()
    val bootstrapper = bootstrapper(changeClock = changeClock, seedDefaultCuenta = { failure })

    assertEquals(failure, bootstrapper.initialize())
    assertEquals(0, changeClock.prepareCalls)
  }

  @Test
  fun `a fresh install seeds one cash cuenta in the stored primary currency`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      val database = TallybookDatabase(driver)
      val monedas = FakeMonedaPrincipalRepository(stored = Moneda.USD)

      assertEquals(
          DataOutcome.Success(Unit),
          databaseBootstrapper(database, monedas).initialize(),
      )

      assertEquals(listOf(Cuenta.defaultCashId(Moneda.USD)), database.liveCuentaIds())
      assertEquals(
          Cuenta(
              id = Cuenta.defaultCashId(Moneda.USD),
              nombre = "account_type_cash",
              tipo = TipoCuenta.EFECTIVO,
              saldoInicial = Money(0, Moneda.USD),
              diaCorte = null,
              archivada = false,
              createdAt = NOW,
              color = TipoCuenta.EFECTIVO.defaultColor,
          ),
          database.cuentaQueries
              .selectCuentaById(Cuenta.defaultCashId(Moneda.USD))
              .executeAsOne()
              .toDomain(),
      )
      assertEquals(
          ChangeStamp.SEED.value to null,
          driver.storedStamps("cuenta", Cuenta.defaultCashId(Moneda.USD)),
      )
    }
  }

  @Test
  fun `a tombstoned default cash id makes the fresh install seed take a new id`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      val database = TallybookDatabase(driver)
      val cashId = Cuenta.defaultCashId(Moneda.COP)
      database.insertCuentaRow(cashCuenta(Moneda.COP), ChangeStamp.SEED)
      driver.tombstone("cuenta", cashId)
      val tombstone = driver.storedStamps("cuenta", cashId)
      val monedas = FakeMonedaPrincipalRepository(stored = Moneda.COP)

      assertEquals(
          DataOutcome.Success(Unit),
          databaseBootstrapper(database, monedas).initialize(),
      )

      val live = database.cuentaQueries.selectAllCuentas().executeAsList().map { it.toDomain() }
      assertEquals(listOf(SEEDED_CASH_ID), live.map { it.id })
      assertEquals(Moneda.COP, live.single().moneda)
      assertEquals(tombstone, driver.storedStamps("cuenta", cashId))
    }
  }

  @Test
  fun `a restart or a primary currency change seeds no further cuenta`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      val database = TallybookDatabase(driver)
      val monedas = FakeMonedaPrincipalRepository(stored = Moneda.COP)
      val bootstrapper = databaseBootstrapper(database, monedas)

      bootstrapper.initialize()
      assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())
      monedas.set(Moneda.MXN)
      assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())

      assertEquals(listOf(Cuenta.defaultCashId(Moneda.COP)), database.liveCuentaIds())
    }
  }

  @Test
  fun `a migrated cuenta in another currency prevents the fresh install seed`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      val database = TallybookDatabase(driver)
      database.insertCuentaRow(cashCuenta(Moneda.USD), ChangeStamp.SEED)
      val monedas = FakeMonedaPrincipalRepository(stored = Moneda.COP)

      assertEquals(
          DataOutcome.Success(Unit),
          databaseBootstrapper(database, monedas).initialize(),
      )

      assertEquals(listOf(Cuenta.defaultCashId(Moneda.USD)), database.liveCuentaIds())
    }
  }

  @Test
  fun `initialize prepares the clock with the stored maximum after seeding`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      val database = createSchemaWithReferences(driver, etiquetaIds = listOf("tag"))
      val tombstoneStamp = ChangeStamp.of(epochMillis = 9_000, counter = 2, node = NODE)
      database.insertLegacy(
          movimiento("live"),
          stamp = ChangeStamp.of(epochMillis = 9_000, counter = 1, node = NODE),
      )
      database.insertLegacy(movimiento("deleted"), stamp = tombstoneStamp)
      driver.tombstone("movimiento", "deleted")
      val events = mutableListOf<String>()
      val changeClock = RecordingChangeClock(events)
      val bootstrapper =
          bootstrapper(
              monedaPrincipal = recordingMonedas(events),
              categoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit), events),
              changeClock = changeClock,
              seedDefaultCuenta = {
                events += "cuenta"
                DataOutcome.Success(Unit)
              },
              storedMaxChangeStamp = {
                database.maxStoredChangeStamp(UnconfinedTestDispatcher(testScheduler))
              },
          )

      assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())
      assertEquals(listOf("moneda", "seed", "cuenta", "prepare"), events)
      assertEquals(
          listOf<DataOutcome<ChangeStamp?>>(DataOutcome.Success(tombstoneStamp)),
          changeClock.storedMaxima,
      )
    }
  }

  @Test
  fun `the stored maximum covers cuenta transferencia and recurrencia stamps`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      val database = createSchemaWithReferences(driver)
      database.insertLegacy(
          movimiento("live"),
          stamp = ChangeStamp.of(epochMillis = 9_000, counter = 0, node = NODE),
      )
      val cuentaStamp = ChangeStamp.of(epochMillis = 9_001, counter = 0, node = NODE)
      database.insertCuentaRow(
          cashCuenta(Moneda.COP).copy(id = "nequi", tipo = TipoCuenta.BANCO),
          cuentaStamp,
      )
      val read: suspend () -> DataOutcome<ChangeStamp?> = {
        database.maxStoredChangeStamp(UnconfinedTestDispatcher(testScheduler))
      }

      assertEquals(DataOutcome.Success(cuentaStamp), read())

      val transferenciaStamp = ChangeStamp.of(epochMillis = 9_002, counter = 0, node = NODE)
      database.insertTransferenciaRow(
          Transferencia(
              id = "move",
              cuentaOrigenId = "nequi",
              cuentaDestinoId = Cuenta.defaultCashId(Moneda.COP),
              montoOrigen = Money(100, Moneda.COP),
              montoDestino = Money(100, Moneda.COP),
              fecha = LocalDate(2026, 10, 1),
              descripcion = null,
              createdAt = NOW,
          ),
          transferenciaStamp,
      )
      driver.tombstone("transferencia", "move")

      assertEquals(DataOutcome.Success(transferenciaStamp), read())

      val recurrenciaStamp = ChangeStamp.of(epochMillis = 9_003, counter = 0, node = NODE)
      database.recurrenciaQueries.insertRecurrencia(
          id = "rent",
          tipo = "GASTO",
          monto_minor = 100,
          titulo = null,
          descripcion = null,
          categoria_id = "cat_comida",
          cuenta_id = Cuenta.defaultCashId(Moneda.COP),
          medio_pago = "EFECTIVO",
          frecuencia = "MENSUAL",
          fecha_ancla = "2026-10-01",
          proxima_fecha = "2026-11-01",
          created_at = NOW.toString(),
          updated_at = recurrenciaStamp.value,
      )
      driver.tombstone("recurrencia", "rent")

      assertEquals(DataOutcome.Success(recurrenciaStamp), read())
    }
  }

  @Test
  fun `initialize fails when the stored maximum is not a change stamp`() = runTest {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      val database = createSchemaWithReferences(driver)
      driver.execute(null, "UPDATE categoria SET updated_at = 'not a stamp'", 0)
      val changeClock = TestChangeClock()
      val bootstrapper =
          bootstrapper(
              changeClock = changeClock,
              storedMaxChangeStamp = {
                database.maxStoredChangeStamp(UnconfinedTestDispatcher(testScheduler))
              },
          )

      val outcome = bootstrapper.initialize()

      assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
      assertEquals(1, changeClock.prepareCalls)
    }
  }

  @Test
  fun `a legacy stored currency becomes the dataset currency and seeds the cash cuenta`() =
      runTest {
        withMonedaStorage { database, monedas ->
          val bootstrapper =
              storedBootstrapper(database, monedas, legacy = { Moneda.MXN }, languageTag = "en-US")

          assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())

          assertEquals(DataOutcome.Success(Moneda.MXN), monedas.monedaPrincipal.first())
          assertEquals(listOf(Cuenta.defaultCashId(Moneda.MXN)), database.liveCuentaIds())
        }
      }

  @Test
  fun `without a legacy currency the dataset currency follows the device region`() = runTest {
    withMonedaStorage { database, monedas ->
      val bootstrapper =
          storedBootstrapper(database, monedas, legacy = { null }, languageTag = "en-US")

      assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())

      assertEquals(DataOutcome.Success(Moneda.USD), monedas.monedaPrincipal.first())
    }
  }

  @Test
  fun `an existing dataset currency is kept and the legacy value is not read`() = runTest {
    withMonedaStorage { database, monedas ->
      monedas.set(Moneda.CLP)
      var legacyReads = 0
      val bootstrapper =
          storedBootstrapper(
              database,
              monedas,
              legacy = {
                legacyReads += 1
                Moneda.MXN
              },
              languageTag = "en-US",
          )

      assertEquals(DataOutcome.Success(Unit), bootstrapper.initialize())

      assertEquals(DataOutcome.Success(Moneda.CLP), monedas.monedaPrincipal.first())
      assertEquals(0, legacyReads)
    }
  }

  @Suppress("LongParameterList")
  private fun bootstrapper(
      monedaPrincipal: MonedaPrincipalRepository = FakeMonedaPrincipalRepository(),
      initialMoneda: suspend () -> Moneda = { Moneda.COP },
      removeLegacyMoneda: suspend () -> Unit = {},
      failures: DataFailureReporter = DataFailureReporter.None,
      categoriaRepository: CategoriaRepository = FakeCategoriaRepository(DataOutcome.Success(Unit)),
      categorySeedProvider: CategorySeedProvider = CategorySeedProvider { resource ->
        resource.key
      },
      changeClock: ChangeClock = TestChangeClock(),
      seedDefaultCuenta: suspend (Cuenta) -> DataOutcome<Unit> = { DataOutcome.Success(Unit) },
      storedMaxChangeStamp: suspend () -> DataOutcome<ChangeStamp?> = { DataOutcome.Success(null) },
  ) =
      LocalDataBootstrapper(
          monedaPrincipal = monedaPrincipal,
          initialMoneda = initialMoneda,
          removeLegacyMoneda = removeLegacyMoneda,
          categoriaRepository = categoriaRepository,
          categorySeedProvider = categorySeedProvider,
          cuentaSeedProvider = CuentaSeedProvider(FixedClock) { resource -> resource.key },
          seedDefaultCuenta = seedDefaultCuenta,
          changeClock = changeClock,
          storedMaxChangeStamp = storedMaxChangeStamp,
          failures = failures,
      )

  private fun TestScope.databaseBootstrapper(
      database: TallybookDatabase,
      monedas: MonedaPrincipalRepository,
  ): LocalDataBootstrapper {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    return bootstrapper(
        monedaPrincipal = monedas,
        seedDefaultCuenta = {
          database.seedDefaultCuenta(it, IdGenerator { SEEDED_CASH_ID }, dispatcher)
        },
        storedMaxChangeStamp = { database.maxStoredChangeStamp(dispatcher) },
    )
  }

  private suspend fun TestScope.withMonedaStorage(
      block: suspend (TallybookDatabase, MonedaPrincipalRepository) -> Unit
  ) {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      val database = TallybookDatabase(driver)
      block(
          database,
          MonedaPrincipalRepositoryImpl(
              database,
              UnconfinedTestDispatcher(testScheduler),
              TestChangeClock(),
          ),
      )
    }
  }

  private fun TestScope.storedBootstrapper(
      database: TallybookDatabase,
      monedas: MonedaPrincipalRepository,
      legacy: suspend () -> Moneda?,
      languageTag: String,
  ): LocalDataBootstrapper {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    return bootstrapper(
        monedaPrincipal = monedas,
        initialMoneda =
            initialMonedaPrincipal(
                legacy,
                object : DeviceLocaleProvider {
                  override fun currentLanguageTag() = languageTag
                },
            ),
        seedDefaultCuenta = {
          database.seedDefaultCuenta(it, IdGenerator { SEEDED_CASH_ID }, dispatcher)
        },
        storedMaxChangeStamp = { database.maxStoredChangeStamp(dispatcher) },
    )
  }

  private fun TallybookDatabase.liveCuentaIds(): List<String> =
      Moneda.entries
          .map(Cuenta::defaultCashId)
          .filter { cuentaQueries.selectCuentaById(it).executeAsOneOrNull() != null }
          .also { check(it.size.toLong() == cuentaQueries.countLiveCuentas().executeAsOne()) }

  private fun movimiento(id: String) =
      Movimiento(
          id = id,
          tipo = TipoMovimiento.GASTO,
          monto = Money(100, Moneda.COP),
          fecha = LocalDate(2026, 10, 1),
          categoriaId = CATEGORIA_OTROS_ID,
          titulo = null,
          descripcion = null,
          createdAt = Instant.parse("2026-10-01T12:00:00Z"),
          cuentaId = Cuenta.defaultCashId(Moneda.COP),
          medio = MedioPago.EFECTIVO,
          etiquetaIds = listOf("tag"),
      )

  private class RecordingChangeClock(private val events: MutableList<String>) : ChangeClock {
    val storedMaxima = mutableListOf<DataOutcome<ChangeStamp?>>()

    override suspend fun prepare(
        storedMax: suspend () -> DataOutcome<ChangeStamp?>
    ): DataOutcome<Unit> {
      events += "prepare"
      val outcome = storedMax()
      storedMaxima += outcome
      return outcome.map {}
    }

    override fun next(): ChangeStamp = error("Bootstrap never issues a stamp")

    override suspend fun resetTo(now: Instant, floor: ChangeStamp?) =
        error("Bootstrap never resets the clock")

    override fun observe(stamp: ChangeStamp, bound: Instant): Boolean =
        error("Bootstrap never observes a stamp")
  }

  private object FixedClock : Clock {
    override fun now(): Instant = NOW
  }

  private companion object {
    const val NODE = "0123456789abcdef"
    val NOW: Instant = Instant.parse("2026-10-24T09:00:00Z")
    const val SEEDED_CASH_ID: String = "cuenta-generated"
  }

  private class RecordingFailureReporter : DataFailureReporter {
    val failures = mutableListOf<Pair<DataOperation, Throwable>>()

    override fun onWrite(operation: DataOperation) = Unit

    override fun onFailure(operation: DataOperation, cause: Throwable) {
      failures += operation to cause
    }
  }

  private fun recordingMonedas(events: MutableList<String>) =
      FakeMonedaPrincipalRepository(
          onInitialize = {
            events += "moneda"
            DataOutcome.Success(Unit)
          }
      )

  private class FakeCategoriaRepository(
      private val seedResult: DataOutcome<Unit>,
      private val events: MutableList<String> = mutableListOf(),
  ) : CategoriaRepository by UnsupportedCategoriaRepository {
    var seedCalls = 0
    val seededCategorias = mutableListOf<List<Categoria>>()

    override fun observeAll(): Flow<DataOutcome<List<Categoria>>> =
        flowOf(DataOutcome.Success(emptyList()))

    override suspend fun getAll(): DataOutcome<List<Categoria>> = DataOutcome.Success(emptyList())

    override suspend fun localizeSeeded(categorias: List<Categoria>): DataOutcome<Unit> =
        DataOutcome.Success(Unit)

    override suspend fun ensureSeeded(categorias: List<Categoria>): DataOutcome<Unit> {
      events += "seed"
      seedCalls += 1
      seededCategorias += categorias
      return seedResult
    }
  }
}
