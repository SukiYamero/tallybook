package com.kurobello.tallybook.core.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.BudgetStatus
import com.kurobello.tallybook.core.model.BudgetTouch
import com.kurobello.tallybook.core.model.CategoriaDraft
import com.kurobello.tallybook.core.model.CategoriaWrite
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.CuentaDraft
import com.kurobello.tallybook.core.model.CuentaWrite
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.EtiquetaWrite
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Presupuesto
import com.kurobello.tallybook.core.model.PresupuestoWrite
import com.kurobello.tallybook.core.model.TipoCuenta
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

/** Rows a merge can leave behind: the same key created on two devices, written as a merge would. */
class DuplicateToleranceTest {

  @Test
  fun `categoria lookups return the lowest id and editing either twin without renaming works`() =
      runTest {
        withWorld { world ->
          world.rawCategoria("dup-b", "Viajes")
          world.rawCategoria("dup-a", "Viajes")
          world.rawCategoria("other", "Mascotas")

          assertEquals(
              "dup-a",
              world.categoria.create(categoria("viajes")).duplicate<CategoriaWrite.Duplicate>().id,
          )
          listOf("dup-a", "dup-b").forEach { id ->
            assertIs<CategoriaWrite.Saved>(
                world.categoria.update(id, categoria("Viajes", "x")).ok()
            )
            assertIs<CategoriaWrite.Saved>(world.categoria.update(id, categoria("VIAJÉS")).ok())
          }
          assertEquals(
              "other",
              world.categoria
                  .update("dup-b", categoria("mascotas"))
                  .duplicate<CategoriaWrite.Duplicate>()
                  .id,
          )
          assertIs<CategoriaWrite.Saved>(world.categoria.update("dup-b", categoria("Nuevo")).ok())
          assertEquals(
              "dup-a",
              world.categoria
                  .update("other", categoria("Viajes"))
                  .duplicate<CategoriaWrite.Duplicate>()
                  .id,
          )
        }
      }

  @Test
  fun `etiqueta lookups return the lowest id and editing either twin without renaming works`() =
      runTest {
        withWorld { world ->
          world.rawEtiqueta("dup-b", "Café")
          world.rawEtiqueta("dup-a", "Café")
          world.rawEtiqueta("other", "Viaje")

          assertEquals(
              "dup-a",
              world.etiqueta.create("cafe").duplicate<EtiquetaWrite.Duplicate>().id,
          )
          listOf("dup-a", "dup-b").forEach { id ->
            assertIs<EtiquetaWrite.Saved>(world.etiqueta.update(id, "Café", "nota").ok())
            assertIs<EtiquetaWrite.Saved>(world.etiqueta.update(id, "CAFÉ", null).ok())
          }
          assertEquals(
              "other",
              world.etiqueta.update("dup-b", "viaje", null).duplicate<EtiquetaWrite.Duplicate>().id,
          )
          assertIs<EtiquetaWrite.Saved>(world.etiqueta.update("dup-b", "Nuevo", null).ok())
          assertEquals(
              "dup-a",
              world.etiqueta.update("other", "Café", null).duplicate<EtiquetaWrite.Duplicate>().id,
          )
          assertEquals(3, (world.etiqueta.observeAll().first() as DataOutcome.Success).data.size)
        }
      }

  @Test
  fun `cuenta lookups return the lowest id and editing either twin without renaming works`() =
      runTest {
        withWorld { world ->
          world.rawCuenta("dup-b", "Nequí", Moneda.COP)
          world.rawCuenta("dup-a", "Nequí", Moneda.COP)
          world.rawCuenta("usd", "Nequí", Moneda.USD)
          world.rawCuenta("other", "Ahorros", Moneda.COP)

          assertEquals(
              "dup-a",
              world.cuenta.create(cuenta("nequi")).duplicate<CuentaWrite.Duplicate>().id,
          )
          listOf("dup-a", "dup-b").forEach { id ->
            assertIs<CuentaWrite.Saved>(world.cuenta.update(id, cuenta("Nequí", saldo = 500)).ok())
            assertIs<CuentaWrite.Saved>(world.cuenta.update(id, cuenta("NEQUI")).ok())
          }
          assertEquals(
              "other",
              world.cuenta.update("dup-b", cuenta("ahorros")).duplicate<CuentaWrite.Duplicate>().id,
          )
          assertIs<CuentaWrite.Saved>(world.cuenta.update("dup-b", cuenta("Nuevo")).ok())
          assertEquals(
              "dup-a",
              world.cuenta.update("other", cuenta("Nequí")).duplicate<CuentaWrite.Duplicate>().id,
          )
          assertEquals(
              Moneda.entries.size + 4,
              (world.cuenta.observeAll().first() as DataOutcome.Success).data.size,
          )
        }
      }

  @Test
  fun `a cuenta twin with a locked currency still reports the lock, not the other twin`() =
      runTest {
        withWorld(locksCurrencyAndType = true) { world ->
          world.rawCuenta("dup-a", "Nequí", Moneda.COP)
          world.rawCuenta("dup-b", "Nequí", Moneda.COP)

          assertEquals(
              CuentaWrite.CurrencyLocked,
              world.cuenta.update("dup-b", cuenta("Nequí", moneda = Moneda.USD)).ok(),
          )
        }
      }

  @Test
  fun `two live budgets for one key do not break any read or write and the highest stamp counts`() =
      runTest {
        withWorld { world ->
          world.rawPresupuesto("p-1", "cat_viajes", 1_000, stamp(1))
          world.rawPresupuesto("p-2", "cat_viajes", 2_000, stamp(2))

          val duplicate =
              world.presupuesto
                  .create("cat_viajes", cop(9_000), TODAY)
                  .duplicate<PresupuestoWrite.Duplicate>()
          assertEquals("p-2", duplicate.existing.id)

          val statuses = world.statuses()
          assertEquals(listOf("p-1", "p-2"), statuses.map { it.presupuesto.id }.sorted())
          world.presupuesto.history("p-1", TODAY).ok()
          world.presupuesto.history("p-2", TODAY).ok()
          world.presupuesto.suggestion("cat_viajes", Moneda.COP, TODAY).ok()
          world.presupuesto.notice(listOf(touch()), TODAY).ok()

          assertEquals(
              Presupuesto("p-2", "cat_viajes", cop(3_000), duplicate.existing.createdAt),
              assertIs<PresupuestoWrite.Saved>(
                      world.presupuesto.updateMonto("p-2", cop(3_000)).ok()
                  )
                  .presupuesto,
          )
          world.presupuesto.delete("p-2").ok()
          assertEquals(
              "p-1",
              world.presupuesto
                  .create("cat_viajes", cop(9_000), TODAY)
                  .duplicate<PresupuestoWrite.Duplicate>()
                  .existing
                  .id,
          )
          assertEquals(listOf("p-1"), world.statuses().map { it.presupuesto.id })
        }
      }

  @Test
  fun `the highest stamp wins even when its id is the higher one`() = runTest {
    withWorld { world ->
      world.rawPresupuesto("p-9", "cat_viajes", 1_000, stamp(7))
      world.rawPresupuesto("p-1", "cat_viajes", 2_000, stamp(3))

      val existing =
          world.presupuesto
              .create("cat_viajes", cop(500), TODAY)
              .duplicate<PresupuestoWrite.Duplicate>()
              .existing

      assertEquals("p-9", existing.id)
    }
  }

  private class World(
      val database: TallybookDatabase,
      val categoria: CategoriaRepository,
      val etiqueta: EtiquetaRepository,
      val cuenta: CuentaRepository,
      val presupuesto: PresupuestoRepository,
  ) {
    suspend fun statuses(): List<BudgetStatus> =
        (presupuesto.observeStatuses(TODAY).first() as DataOutcome.Success).data

    fun rawCategoria(id: String, nombre: String) {
      database.categoriaQueries.upsertCategoriaRaw(
          id,
          nombre,
          null,
          CategoryIcon.TAG.storageKey,
          CategoryTint.NEUTRAL.storageKey,
          null,
          "usuario",
          0,
          stamp(1).value,
          null,
      )
    }

    fun rawEtiqueta(id: String, nombre: String) {
      database.etiquetaQueries.upsertEtiquetaRaw(
          id,
          nombre,
          null,
          NOW.toString(),
          stamp(1).value,
          null,
      )
    }

    fun rawCuenta(id: String, nombre: String, moneda: Moneda) {
      database.cuentaQueries.upsertCuentaRaw(
          id,
          nombre,
          TipoCuenta.BANCO.name,
          moneda.name,
          0,
          null,
          TipoCuenta.BANCO.defaultColor.storageKey,
          0,
          NOW.toString(),
          stamp(1).value,
          null,
      )
    }

    fun rawPresupuesto(id: String, categoriaId: String, minor: Long, stamp: ChangeStamp) {
      database.presupuestoQueries.upsertPresupuestoRaw(
          id,
          categoriaId,
          Moneda.COP.name,
          minor,
          NOW.toString(),
          stamp.value,
          null,
      )
    }
  }

  private suspend fun TestScope.withWorld(
      locksCurrencyAndType: Boolean = false,
      block: suspend (World) -> Unit,
  ) {
    val file = File.createTempFile("tallybook-duplicates", ".db")
    val driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    try {
      val database = createSchemaWithReferences(driver)
      val dispatcher = StandardTestDispatcher(testScheduler)
      val changeClock = TestChangeClock()
      var nextId = 0
      block(
          World(
              database = database,
              categoria =
                  CategoriaRepositoryImpl(
                      database,
                      dispatcher,
                      IdGenerator { "categoria-${++nextId}" },
                      changeClock,
                  ),
              etiqueta =
                  EtiquetaRepositoryImpl(
                      database,
                      dispatcher,
                      IdGenerator { "etiqueta-${++nextId}" },
                      FixedClock,
                      changeClock,
                  ),
              cuenta =
                  CuentaRepositoryImpl(
                      database = database,
                      dispatcher = dispatcher,
                      idGenerator = IdGenerator { "cuenta-${++nextId}" },
                      clock = FixedClock,
                      changeClock = changeClock,
                      locksCurrencyAndType = locksCurrencyAndType,
                  ),
              presupuesto =
                  PresupuestoRepositoryImpl(
                      database = database,
                      dispatcher = dispatcher,
                      idGenerator = IdGenerator { "presupuesto-${++nextId}" },
                      clock = FixedClock,
                      changeClock = changeClock,
                  ),
          )
      )
    } finally {
      driver.close()
      file.delete()
    }
  }

  private object FixedClock : Clock {
    override fun now(): Instant = NOW
  }
}

private val NOW = Instant.parse("2026-11-18T18:00:00Z")
private val TODAY = LocalDate(2026, 11, 18)

private fun stamp(millis: Long) =
    ChangeStamp.of(epochMillis = 1_700_000_000_000 + millis, counter = 0, node = "00000000000000bb")

private fun cop(minor: Long) = Money(minor, Moneda.COP)

private fun touch() = BudgetTouch("cat_viajes", null, Moneda.COP, TODAY)

private fun categoria(nombre: String, descripcion: String? = null) =
    CategoriaDraft(nombre, CategoryIcon.TAG, CategoryTint.NEUTRAL, descripcion)

private fun cuenta(nombre: String, saldo: Long = 0, moneda: Moneda = Moneda.COP) =
    CuentaDraft(nombre, TipoCuenta.BANCO, Money(saldo, moneda), null, TipoCuenta.BANCO.defaultColor)

private fun <T> DataOutcome<T>.ok(): T = assertIs<DataOutcome.Success<T>>(this).data

private inline fun <reified D : Any> DataOutcome<*>.duplicate(): D = assertIs<D>(ok())

private val CategoriaWrite.Duplicate.id: String
  get() = existing.id

private val EtiquetaWrite.Duplicate.id: String
  get() = existing.id

private val CuentaWrite.Duplicate.id: String
  get() = existing.id
