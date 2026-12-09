package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoChanges
import com.kurobello.tallybook.core.model.MovimientoUpdateResult
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import kotlin.test.fail
import kotlinx.datetime.LocalDate

private val CASH = Cuenta.defaultCashId(Moneda.COP)

private fun <T> DataOutcome<T>.orFail(what: String): T =
    when (this) {
      is DataOutcome.Success -> data
      is DataOutcome.Failure -> fail("$what failed locally: $error")
    }

/** Adds a gasto as the person would, with an ID that no other device of the world can produce. */
internal suspend fun SimDevice.insertMovimiento(minor: Long, dayOfMonth: Int = 1): String {
  val id = "m-${ids.next()}"
  val movimiento =
      Movimiento(
          id = id,
          tipo = TipoMovimiento.GASTO,
          monto = Money(minor, Moneda.COP),
          fecha = LocalDate(2026, 1, dayOfMonth),
          categoriaId = CATEGORIA_OTROS_ID,
          titulo = "t-$id",
          descripcion = null,
          createdAt = clock.now(),
          cuentaId = CASH,
          medio = MedioPago.EFECTIVO,
          etiquetaIds = emptyList(),
      )
  inSession<MovimientoRepository>().insert(movimiento).orFail("insert $id")
  return id
}

/** Changes the amount of the gasto [id]; the title says who edited it. */
internal suspend fun SimDevice.editMovimiento(id: String, minor: Long, dayOfMonth: Int = 1) {
  val changes =
      MovimientoChanges(
          tipo = TipoMovimiento.GASTO,
          monto = Money(minor, Moneda.COP),
          fecha = LocalDate(2026, 1, dayOfMonth),
          categoriaId = CATEGORIA_OTROS_ID,
          etiquetaIds = emptyList(),
          titulo = "e$index-$minor",
          descripcion = null,
          cuentaId = CASH,
          medio = MedioPago.EFECTIVO,
      )
  val result = inSession<MovimientoRepository>().update(id, changes).orFail("update $id")
  check(result == MovimientoUpdateResult.Updated) { "update $id answered $result" }
}

internal suspend fun SimDevice.deleteMovimiento(id: String) {
  checkNotNull(inSession<MovimientoRepository>().deleteAndCapture(id).orFail("delete $id")) {
    "delete $id captured nothing"
  }
}

/** The live gastos the device holds, by ID, with their amounts in minor units. */
internal fun SimDevice.liveMovimientos(): Map<String, Long> =
    inSession<TallybookDatabase>()
        .selectAllAggregates()
        .map { it.root }
        .filterIsInstance<MovimientoRow>()
        .filter { it.deletedAt == null }
        .associate { it.id to it.montoMinor }
