package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.PresupuestoRepository
import com.kurobello.tallybook.core.data.RecurrenciaRepository
import com.kurobello.tallybook.core.data.TransferenciaRepository
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.CategoriaDraft
import com.kurobello.tallybook.core.model.CategoriaWrite
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.CuentaDraft
import com.kurobello.tallybook.core.model.CuentaWrite
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.EtiquetaWrite
import com.kurobello.tallybook.core.model.Frecuencia
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.OccurrenceResult
import com.kurobello.tallybook.core.model.PresupuestoWrite
import com.kurobello.tallybook.core.model.Recurrencia
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.Transferencia
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlin.test.assertIs
import kotlin.test.fail
import kotlinx.datetime.LocalDate

/** The date every repair scenario calls "today" when a repository asks. */
internal val REPAIR_TODAY = LocalDate(2026, 1, 15)

private fun <T> DataOutcome<T>.value(what: String): T =
    when (this) {
      is DataOutcome.Success -> data
      is DataOutcome.Failure -> fail("$what failed locally: $error")
    }

/** A new, empty cash-type cuenta in pesos; returns its ID. */
internal suspend fun SimDevice.newCuenta(name: String): String {
  val draft = CuentaDraft(name, TipoCuenta.EFECTIVO, Money(0, Moneda.COP), null, CategoryTint.BLUE)
  val saved = inSession<CuentaRepository>().create(draft).value("create cuenta $name")
  return assertIs<CuentaWrite.Saved>(saved).cuenta.id
}

internal suspend fun SimDevice.deleteCuenta(id: String) {
  inSession<CuentaRepository>().delete(id).value("delete cuenta $id")
}

internal suspend fun SimDevice.archiveCuenta(id: String) {
  inSession<CuentaRepository>().setArchivada(id, true).value("archive cuenta $id")
}

internal suspend fun SimDevice.unarchiveCuenta(id: String) {
  inSession<CuentaRepository>().setArchivada(id, false).value("unarchive cuenta $id")
}

/** A custom categoria; returns its ID. */
internal suspend fun SimDevice.newCategoria(name: String): String {
  val draft = CategoriaDraft(name, CategoryIcon.BANKNOTE, CategoryTint.BLUE, null)
  val saved = inSession<CategoriaRepository>().create(draft).value("create categoria $name")
  return assertIs<CategoriaWrite.Saved>(saved).categoria.id
}

internal suspend fun SimDevice.deleteCategoria(id: String) {
  inSession<CategoriaRepository>().delete(id).value("delete categoria $id")
}

internal suspend fun SimDevice.newEtiqueta(name: String): String {
  val saved = inSession<EtiquetaRepository>().create(name).value("create etiqueta $name")
  return assertIs<EtiquetaWrite.Saved>(saved).etiqueta.id
}

internal suspend fun SimDevice.deleteEtiqueta(id: String) {
  inSession<EtiquetaRepository>().delete(id).value("delete etiqueta $id")
}

internal suspend fun SimDevice.newPresupuesto(categoriaId: String, minor: Long): String {
  val saved =
      inSession<PresupuestoRepository>()
          .create(categoriaId, Money(minor, Moneda.COP), REPAIR_TODAY)
          .value("create presupuesto")
  return assertIs<PresupuestoWrite.Saved>(saved).presupuesto.id
}

/** A gasto on [cuentaId] under [categoriaId], linked to [etiquetaIds]; returns its ID. */
internal suspend fun SimDevice.gastoOn(
    cuentaId: String,
    minor: Long,
    categoriaId: String = CATEGORIA_OTROS_ID,
    etiquetaIds: List<String> = emptyList(),
): String {
  val id = "m-${ids.next()}"
  val movimiento =
      Movimiento(
          id = id,
          tipo = TipoMovimiento.GASTO,
          monto = Money(minor, Moneda.COP),
          fecha = LocalDate(2026, 1, 5),
          categoriaId = categoriaId,
          titulo = "t-$id",
          descripcion = null,
          createdAt = clock.now(),
          cuentaId = cuentaId,
          medio = MedioPago.EFECTIVO,
          etiquetaIds = etiquetaIds,
      )
  inSession<MovimientoRepository>().insert(movimiento).value("insert $id")
  return id
}

internal suspend fun SimDevice.transferencia(from: String, to: String, minor: Long): String {
  val id = "t-${ids.next()}"
  val transferencia =
      Transferencia(
          id = id,
          cuentaOrigenId = from,
          cuentaDestinoId = to,
          montoOrigen = Money(minor, Moneda.COP),
          montoDestino = Money(minor, Moneda.COP),
          fecha = LocalDate(2026, 1, 1),
          descripcion = null,
          createdAt = clock.now(),
      )
  inSession<TransferenciaRepository>().insert(transferencia).value("insert $id")
  return id
}

/** A monthly recurrencia whose first occurrence is 2026-02-10. */
internal suspend fun SimDevice.newRecurrencia(): Recurrencia {
  val id = "m-${ids.next()}"
  val base =
      Movimiento(
          id = id,
          tipo = TipoMovimiento.GASTO,
          monto = Money(5_000, Moneda.COP),
          fecha = LocalDate(2026, 1, 10),
          categoriaId = CATEGORIA_OTROS_ID,
          titulo = "rent",
          descripcion = null,
          createdAt = clock.now(),
          cuentaId = Cuenta.defaultCashId(Moneda.COP),
          medio = MedioPago.EFECTIVO,
      )
  return inSession<RecurrenciaRepository>()
      .create(base, Frecuencia.MENSUAL, LocalDate(2026, 1, 10))
      .value("create recurrencia")
}

internal val FIRST_OCCURRENCE = LocalDate(2026, 2, 10)

/** Confirms ("Pagado") the oldest pending occurrence as [minor]; `Done` is the new gasto. */
internal suspend fun SimDevice.confirmOccurrence(id: String, minor: Long): OccurrenceResult =
    inSession<RecurrenciaRepository>()
        .confirm(id, FIRST_OCCURRENCE, Money(minor, Moneda.COP), FIRST_OCCURRENCE)
        .value("confirm $id")

/** Confirms the occurrence of [due], which the device's template is due on. */
internal suspend fun SimDevice.confirmOccurrenceOf(
    id: String,
    due: LocalDate,
    minor: Long,
): OccurrenceResult =
    inSession<RecurrenciaRepository>()
        .confirm(id, due, Money(minor, Moneda.COP), due)
        .value("confirm $id")

/** Skips ("Saltar") the oldest pending occurrence. */
internal suspend fun SimDevice.skipOccurrence(id: String): OccurrenceResult =
    inSession<RecurrenciaRepository>().skip(id, FIRST_OCCURRENCE).value("skip $id")

/**
 * The live cuentas, archived included, by ID with their `archivada` flag, as the device holds them.
 */
internal fun SimWorld.cuentas(index: Int): Map<String, Boolean> =
    aggregates(index)
        .map { it.root }
        .filterIsInstance<CuentaRow>()
        .filter { it.deletedAt == null }
        .associate { it.id to (it.archivada != 0L) }

internal fun SimWorld.liveMovimientoIds(index: Int): Set<String> =
    aggregates(index)
        .map { it.root }
        .filterIsInstance<MovimientoRow>()
        .filter { it.deletedAt == null }
        .mapTo(sortedSetOf()) { it.id }

internal fun SimWorld.liveTransferenciaIds(index: Int): Set<String> =
    aggregates(index)
        .map { it.root }
        .filterIsInstance<TransferenciaRow>()
        .filter { it.deletedAt == null }
        .mapTo(sortedSetOf()) { it.id }

internal fun SimWorld.livePresupuestos(index: Int): List<PresupuestoRow> =
    aggregates(index)
        .map { it.root }
        .filterIsInstance<PresupuestoRow>()
        .filter { it.deletedAt == null }

/** The etiquetas the live movimiento [id] links on device [index]. */
internal fun SimWorld.etiquetasOf(index: Int, id: String): List<String> =
    aggregates(index)
        .filter { it.root is MovimientoRow && it.root.id == id }
        .flatMap { it.children }
        .filterIsInstance<MovimientoEtiquetaRow>()
        .map { it.etiquetaId }
