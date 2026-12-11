package com.kurobello.tallybook.core.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Frecuencia
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoChanges
import com.kurobello.tallybook.core.model.Recurrencia
import com.kurobello.tallybook.core.model.TipoMovimiento
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

/**
 * A change to a child link must bump the root's stamp, or the sync engine would never see the
 * aggregate change. Each case runs through the real repositories and reads the stored maximum.
 */
class ChangeStampRevisionTest {

  @Test
  fun `adding and removing a tag on a movimiento each raise the max stamp`() = runTest {
    withFixture { fixture ->
      fixture.movimientos.insert(movimiento())
      val afterInsert = fixture.maxStamp()

      fixture.movimientos.update(ID, movimiento().changes(etiquetaIds = listOf("tag_a")))
      val afterAdd = fixture.maxStamp()
      fixture.movimientos.update(ID, movimiento().changes(etiquetaIds = emptyList()))
      val afterRemove = fixture.maxStamp()

      assertTrue(afterAdd > afterInsert, "adding a tag left the max stamp at $afterInsert")
      assertTrue(afterRemove > afterAdd, "removing a tag left the max stamp at $afterAdd")
      assertEquals(fixture.changeClock.issuedStamps.last().value, afterRemove)
    }
  }

  @Test
  fun `adding and removing a tag on a recurrencia each raise the max stamp`() = runTest {
    withFixture { fixture ->
      val created =
          assertIs<DataOutcome.Success<Recurrencia>>(
                  fixture.recurrencias.create(movimiento(), Frecuencia.MENSUAL, TODAY)
              )
              .data
      val afterCreate = fixture.maxStamp()

      fixture.recurrencias.update(
          created.id,
          created.draft.copy(etiquetaIds = listOf("tag_a")),
          TODAY,
      )
      val afterAdd = fixture.maxStamp()
      fixture.recurrencias.update(
          created.id,
          created.draft.copy(etiquetaIds = emptyList()),
          TODAY,
      )
      val afterRemove = fixture.maxStamp()

      assertTrue(afterAdd > afterCreate, "adding a tag left the max stamp at $afterCreate")
      assertTrue(afterRemove > afterAdd, "removing a tag left the max stamp at $afterAdd")
      assertEquals(fixture.changeClock.issuedStamps.last().value, afterRemove)
    }
  }

  @Test
  fun `deleting an etiqueta that has links raises the max stamp`() = runTest {
    withFixture { fixture ->
      fixture.movimientos.insert(movimiento(etiquetaIds = listOf("tag_a")))
      fixture.recurrencias.create(
          movimiento(id = "rent", etiquetaIds = listOf("tag_a")),
          Frecuencia.MENSUAL,
          TODAY,
      )
      val before = fixture.maxStamp()

      assertEquals(DataOutcome.Success(Unit), fixture.etiquetas.delete("tag_a"))

      assertTrue(fixture.maxStamp() > before, "deleting the etiqueta left the max stamp at $before")
      assertEquals(fixture.changeClock.issuedStamps.last().value, fixture.maxStamp())
    }
  }

  private class Fixture(
      val database: TallybookDatabase,
      val changeClock: TestChangeClock,
      val movimientos: MovimientoRepository,
      val recurrencias: RecurrenciaRepository,
      val etiquetas: EtiquetaRepository,
  ) {
    fun maxStamp(): String =
        requireNotNull(database.changeStampQueries.selectMaxChangeStamp().executeAsOne().max_stamp)
  }

  private suspend fun TestScope.withFixture(block: suspend (Fixture) -> Unit) {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      val database = createSchemaWithReferences(driver, etiquetaIds = listOf("tag_a", "tag_b"))
      val changeClock = TestChangeClock()
      val dispatcher = StandardTestDispatcher(testScheduler)
      var nextId = 0
      val idGenerator = IdGenerator { "id-${++nextId}" }
      block(
          Fixture(
              database = database,
              changeClock = changeClock,
              movimientos = MovimientoRepositoryImpl(database, dispatcher, changeClock),
              recurrencias =
                  RecurrenciaRepositoryImpl(
                      database = database,
                      dispatcher = dispatcher,
                      idGenerator = idGenerator,
                      clock = FixedClock,
                      changeClock = changeClock,
                  ),
              etiquetas =
                  EtiquetaRepositoryImpl(
                      database = database,
                      dispatcher = dispatcher,
                      idGenerator = idGenerator,
                      clock = FixedClock,
                      changeClock = changeClock,
                  ),
          )
      )
    }
  }

  private fun movimiento(id: String = ID, etiquetaIds: List<String> = emptyList()) =
      Movimiento(
          id = id,
          tipo = TipoMovimiento.GASTO,
          monto = Money(120_000, Moneda.COP),
          fecha = TODAY,
          categoriaId = "cat_comida",
          titulo = null,
          descripcion = null,
          createdAt = CREATED,
          cuentaId = Cuenta.defaultCashId(Moneda.COP),
          medio = MedioPago.EFECTIVO,
          etiquetaIds = etiquetaIds,
      )

  private fun Movimiento.changes(etiquetaIds: List<String>) =
      MovimientoChanges(
          tipo,
          monto,
          fecha,
          categoriaId,
          etiquetaIds,
          titulo,
          descripcion,
          cuentaId,
          medio,
      )

  private object FixedClock : Clock {
    override fun now(): Instant = CREATED
  }

  private companion object {
    const val ID = "gasto"
    val TODAY = LocalDate(2026, 1, 31)
    val CREATED = Instant.parse("2026-01-31T15:00:00Z")
  }
}
