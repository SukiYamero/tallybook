package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CuentaRepository
import com.kurobello.tallybook.core.data.EtiquetaRepository
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.PresupuestoRepository
import com.kurobello.tallybook.core.data.RecurrenciaRepository
import com.kurobello.tallybook.core.data.TransferenciaRepository
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.CategoriaDraft
import com.kurobello.tallybook.core.model.CategoriaWrite
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.CuentaArchive
import com.kurobello.tallybook.core.model.CuentaDelete
import com.kurobello.tallybook.core.model.CuentaDraft
import com.kurobello.tallybook.core.model.CuentaWrite
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.EtiquetaWrite
import com.kurobello.tallybook.core.model.Frecuencia
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoChanges
import com.kurobello.tallybook.core.model.OccurrenceResult
import com.kurobello.tallybook.core.model.PresupuestoWrite
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.Transferencia
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncRoot
import kotlin.test.fail
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

private val MONEDAS = listOf(Moneda.COP, Moneda.USD, Moneda.MXN, Moneda.CLP)
private val BUDGET_MONEDAS = listOf(Moneda.COP, Moneda.USD)
private val DEFAULT_CASH = Moneda.entries.map { Cuenta.defaultCashId(it) }.toSet()

/** The budgets random steps create; the probes keep their own categorias apart from these. */
private val BUDGET_CATEGORIAS =
    listOf("cat_comida", "cat_transporte", "cat_hogar", "cat_compras", "cat_salud", "cat_ocio")

private const val PROBE_MINOR = 4_321L
private const val FIRST_OCCURRENCE_DAY = 5

/** What a step that the device's own rules may refuse did. */
internal sealed interface Attempt<out T> {
  data class Done<T>(val value: T) : Attempt<T>

  /** The repository refused on its rules (unknown or archived cuenta, tombstoned tag...). */
  data class Refused(val reason: String) : Attempt<Nothing>
}

internal fun <T> Attempt<T>.valueOrNull(): T? = (this as? Attempt.Done)?.value

/**
 * The person's operations on a device, written against the repositories of its open dataset. A pick
 * selects among the rows the device holds at that moment, in ID order, so a replay chooses the same
 * ones. A refusal on the repository's own rules is logged, not a failure: what a device may do
 * depends on what it has heard of; a storage failure is.
 */
internal class WorldActions(private val world: SimWorld, private val writes: WriteLog) {
  private val undo = HashMap<Int, ArrayDeque<Movimiento>>()
  private var counter = 0

  fun rows(device: SimDevice): List<SyncAggregate> =
      device.inSession<TallybookDatabase>().selectAllAggregates()

  private inline fun <reified T : SyncRoot> SimDevice.live(): List<T> =
      rows(this)
          .map { it.root }
          .filterIsInstance<T>()
          .filter { it.deletedAt == null }
          .sortedBy { it.key.id }

  fun liveCuentas(device: SimDevice): List<CuentaRow> = device.live<CuentaRow>()

  fun todayOf(device: SimDevice): LocalDate = device.clock.now().toLocalDateTime(TimeZone.UTC).date

  private fun <T> SimDevice.attempt(what: String, outcome: DataOutcome<T>): Attempt<T> =
      when (outcome) {
        is DataOutcome.Success -> Attempt.Done(outcome.data)
        is DataOutcome.Failure ->
            if (outcome.error is DataError.InvalidInput) {
              log.add("  refused: $what: ${outcome.error.message}")
              Attempt.Refused(outcome.error.message.orEmpty())
            } else {
              fail("$what failed locally on device $index: ${outcome.error}")
            }
      }

  private fun <T> List<T>.pick(pick: Int): T? =
      if (isEmpty()) null else this[Math.floorMod(pick, size)]

  private fun skipped(device: SimDevice, what: String) = device.log.add("  skipped: $what")

  /** An active cuenta in pesos, the only kind the generated movimientos are written to. */
  fun cashLike(device: SimDevice, pick: Int): String? =
      liveCuentas(device)
          .filter { it.archivada == 0L && it.moneda == Moneda.COP.name }
          .pick(pick)
          ?.id

  private fun tagsFor(device: SimDevice, pick: Int): List<String> {
    val ids = device.live<EtiquetaRow>().map { it.id }
    if (ids.isEmpty()) return emptyList()
    val first = ids[Math.floorMod(pick, ids.size)]
    val second = ids[Math.floorMod(pick / 7, ids.size)]
    return listOfNotNull(first, second.takeIf { it != first && pick % 3 == 0 })
  }

  suspend fun add(device: SimDevice, step: WorldStep.Add) {
    val cuenta = cashLike(device, step.cuentaPick) ?: return skipped(device, "no active cuenta")
    insertMovimiento(
        device,
        step.minor,
        step.dayOfMonth,
        cuenta,
        CATEGORIA_OTROS_ID,
        tagsFor(device, step.tagPick),
    )
  }

  /** Inserts a gasto and returns its ID, `null` if the device refused it. */
  suspend fun insertMovimiento(
      device: SimDevice,
      minor: Long,
      dayOfMonth: Int,
      cuentaId: String,
      categoriaId: String = CATEGORIA_OTROS_ID,
      etiquetaIds: List<String> = emptyList(),
  ): String? {
    val id = "m-${device.ids.next()}"
    val movimiento =
        Movimiento(
            id = id,
            tipo = TipoMovimiento.GASTO,
            monto = Money(minor, Moneda.COP),
            fecha = LocalDate(2026, 1, dayOfMonth),
            categoriaId = categoriaId,
            titulo = "t-$id",
            descripcion = null,
            createdAt = device.clock.now(),
            cuentaId = cuentaId,
            medio = MedioPago.EFECTIVO,
            etiquetaIds = etiquetaIds,
        )
    val result =
        device.attempt("insert $id", device.inSession<MovimientoRepository>().insert(movimiento))
    return id.takeIf { result is Attempt.Done }
  }

  suspend fun edit(device: SimDevice, step: WorldStep.Edit) {
    val row =
        device.live<MovimientoRow>().pick(step.pick) ?: return skipped(device, "no movimiento")
    val changes =
        MovimientoChanges(
            tipo = TipoMovimiento.GASTO,
            monto = Money(step.minor, Moneda.COP),
            fecha = LocalDate.parse(row.fecha),
            categoriaId = row.categoriaId,
            etiquetaIds = tagsFor(device, step.tagPick),
            titulo = "e-${++counter}",
            descripcion = null,
            cuentaId = row.cuentaId,
            medio = MedioPago.EFECTIVO,
        )
    device.attempt(
        "update ${row.id}",
        device.inSession<MovimientoRepository>().update(row.id, changes),
    )
  }

  suspend fun delete(device: SimDevice, step: WorldStep.Delete) {
    val row =
        device.live<MovimientoRow>().pick(step.pick) ?: return skipped(device, "no movimiento")
    val captured =
        device
            .attempt(
                "delete ${row.id}",
                device.inSession<MovimientoRepository>().deleteAndCapture(row.id),
            )
            .valueOrNull()
    if (captured != null) undo.getOrPut(device.index) { ArrayDeque() }.addLast(captured)
  }

  suspend fun undo(device: SimDevice) {
    val movimiento =
        undo[device.index]?.removeLastOrNull() ?: return skipped(device, "nothing to undo")
    val result =
        device.attempt(
            "restore ${movimiento.id}",
            device.inSession<MovimientoRepository>().restoreDeleted(movimiento),
        )
    device.log.add("  restore ${movimiento.id} -> $result")
  }

  suspend fun addTag(device: SimDevice, step: WorldStep.AddTag) {
    device.attempt(
        "create tag",
        device.inSession<EtiquetaRepository>().create("tag-${step.label}-${++counter}"),
    )
  }

  suspend fun renameTag(device: SimDevice, step: WorldStep.RenameTag) {
    val row = device.live<EtiquetaRow>().pick(step.pick) ?: return skipped(device, "no etiqueta")
    device.attempt(
        "rename tag",
        device
            .inSession<EtiquetaRepository>()
            .update(row.id, "renamed-${step.label}-${++counter}", null),
    )
  }

  suspend fun deleteTag(device: SimDevice, step: WorldStep.DeleteTag) {
    val row = device.live<EtiquetaRow>().pick(step.pick) ?: return skipped(device, "no etiqueta")
    device.attempt("delete tag", device.inSession<EtiquetaRepository>().delete(row.id))
  }

  suspend fun setMoneda(device: SimDevice, step: WorldStep.SetMonedaPrincipal) {
    val moneda = MONEDAS[Math.floorMod(step.pick, MONEDAS.size)]
    device.attempt("set moneda", device.inSession<MonedaPrincipalRepository>().set(moneda))
  }

  private fun draft(nombre: String, moneda: Moneda) =
      CuentaDraft(nombre, TipoCuenta.EFECTIVO, Money(0, moneda), null, CategoryTint.BLUE)

  suspend fun createCuenta(device: SimDevice, moneda: Moneda, label: String = "cuenta"): String? {
    val write =
        device
            .attempt(
                "create cuenta",
                device.inSession<CuentaRepository>().create(draft("$label-${++counter}", moneda)),
            )
            .valueOrNull()
    return (write as? CuentaWrite.Saved)?.cuenta?.id
  }

  suspend fun addCuenta(device: SimDevice, step: WorldStep.AddCuenta) {
    createCuenta(device, MONEDAS[Math.floorMod(step.monedaPick, MONEDAS.size)])
  }

  /**
   * A cuenta the person created: the seeded cash cuentas are never archived or deleted by steps.
   */
  private fun custom(device: SimDevice, pick: Int): CuentaRow? =
      liveCuentas(device).filter { it.id !in DEFAULT_CASH }.pick(pick)

  suspend fun archiveCuenta(device: SimDevice, step: WorldStep.ArchiveCuenta) {
    val row = custom(device, step.pick) ?: return skipped(device, "no custom cuenta")
    device.attempt(
        "archive cuenta",
        device.inSession<CuentaRepository>().setArchivada(row.id, step.archived),
    )
  }

  suspend fun deleteCuenta(device: SimDevice, step: WorldStep.DeleteCuenta) {
    val row = custom(device, step.pick) ?: return skipped(device, "no custom cuenta")
    device.attempt("delete cuenta", device.inSession<CuentaRepository>().delete(row.id))
  }

  /** The Google dataset locks a cuenta's currency from creation: every change is refused. */
  suspend fun refuseCuentaChange(device: SimDevice, step: WorldStep.RefuseCuentaChange) {
    val row = liveCuentas(device).pick(step.pick) ?: return skipped(device, "no cuenta")
    val current = Moneda.valueOf(row.moneda)
    val others = MONEDAS.filter { it != current }
    val moneda = others[Math.floorMod(step.monedaPick, others.size)]
    val write =
        device
            .attempt(
                "change cuenta",
                device
                    .inSession<CuentaRepository>()
                    .update(
                        row.id,
                        CuentaDraft(
                            row.nombre,
                            TipoCuenta.valueOf(row.tipo),
                            Money(row.saldoInicialMinor, moneda),
                            row.diaCorte?.toInt(),
                            CategoryTint.BLUE,
                        ),
                    ),
            )
            .valueOrNull()
    if (write != null && write != CuentaWrite.CurrencyLocked) {
      fail("Changing the currency of ${row.id} on device ${device.index} answered $write")
    }
  }

  suspend fun addPresupuesto(device: SimDevice, step: WorldStep.AddPresupuesto) {
    val categoria = BUDGET_CATEGORIAS[Math.floorMod(step.categoriaPick, BUDGET_CATEGORIAS.size)]
    val moneda = BUDGET_MONEDAS[Math.floorMod(step.monedaPick, BUDGET_MONEDAS.size)]
    device.attempt(
        "create presupuesto",
        device
            .inSession<PresupuestoRepository>()
            .create(categoria, Money(step.minor, moneda), todayOf(device)),
    )
  }

  suspend fun editPresupuesto(device: SimDevice, step: WorldStep.EditPresupuesto) {
    val row =
        device.live<PresupuestoRow>().pick(step.pick) ?: return skipped(device, "no presupuesto")
    device.attempt(
        "edit presupuesto",
        device
            .inSession<PresupuestoRepository>()
            .updateMonto(row.id, Money(step.minor, Moneda.valueOf(row.moneda))),
    )
  }

  suspend fun deletePresupuesto(device: SimDevice, step: WorldStep.DeletePresupuesto) {
    val row =
        device.live<PresupuestoRow>().pick(step.pick) ?: return skipped(device, "no presupuesto")
    device.attempt("delete presupuesto", device.inSession<PresupuestoRepository>().delete(row.id))
  }

  suspend fun addRecurrencia(device: SimDevice, step: WorldStep.AddRecurrencia): String? {
    val cuenta =
        cashLike(device, step.frecuenciaPick)
            ?: return null.also { skipped(device, "no active cuenta") }
    val id = "m-${device.ids.next()}"
    val fecha = LocalDate(2026, 1, FIRST_OCCURRENCE_DAY)
    val movimiento =
        Movimiento(
            id = id,
            tipo = TipoMovimiento.GASTO,
            monto = Money(step.minor, Moneda.COP),
            fecha = fecha,
            categoriaId = CATEGORIA_OTROS_ID,
            titulo = "r-$id",
            descripcion = null,
            createdAt = device.clock.now(),
            cuentaId = cuenta,
            medio = MedioPago.EFECTIVO,
            etiquetaIds = emptyList(),
        )
    val frecuencia = Frecuencia.entries[Math.floorMod(step.frecuenciaPick, Frecuencia.entries.size)]
    return device
        .attempt(
            "create recurrencia",
            device.inSession<RecurrenciaRepository>().create(movimiento, frecuencia, fecha),
        )
        .valueOrNull()
        ?.id
  }

  fun recurrencia(device: SimDevice, id: String): RecurrenciaRow? =
      device.live<RecurrenciaRow>().firstOrNull { it.id == id }

  /**
   * Confirms the occurrence a recurrencia is due on, whatever this device has heard of: a device
   * whose template is behind confirms an occurrence another already did, which moves the template
   * back under last-writer-wins. That outcome is accepted; the world only checks that no occurrence
   * is duplicated or lost and that the devices agree on the template. Returns whether the
   * occurrence was behind one some device had already confirmed.
   */
  suspend fun confirm(device: SimDevice, step: WorldStep.ConfirmOccurrence): Boolean {
    val template =
        device.live<RecurrenciaRow>().pick(step.pick)
            ?: return false.also { skipped(device, "no recurrencia") }
    return confirm(device, template, step.minor)
  }

  suspend fun confirm(device: SimDevice, template: RecurrenciaRow, minor: Long): Boolean {
    val due = LocalDate.parse(template.proximaFecha)
    val stale = writes.occurrences.any { it.recurrenciaId == template.id && it.occurrence > due }
    val result =
        device
            .attempt(
                "confirm ${template.id}",
                device
                    .inSession<RecurrenciaRepository>()
                    .confirm(template.id, due, Money(minor, Moneda.COP), due),
            )
            .valueOrNull()
    device.log.add("  confirm ${template.id} @$due -> ${result?.let { it::class.simpleName }}")
    if (result is OccurrenceResult.Done || result is OccurrenceResult.AlreadyConfirmed) {
      writes.confirmed(template.id, LocalDate.parse(template.fechaAncla), due)
    }
    return stale
  }

  // Repair probes

  suspend fun transferencia(device: SimDevice, from: String, to: String, minor: Long): String? {
    val id = "t-${device.ids.next()}"
    val monto = Money(minor, Moneda.COP)
    val result =
        device.attempt(
            "insert transferencia",
            device
                .inSession<TransferenciaRepository>()
                .insert(
                    Transferencia(
                        id = id,
                        cuentaOrigenId = from,
                        cuentaDestinoId = to,
                        montoOrigen = monto,
                        montoDestino = monto,
                        fecha = LocalDate(2026, 1, 1),
                        descripcion = null,
                        createdAt = device.clock.now(),
                    ),
                ),
        )
    return id.takeIf { result is Attempt.Done }
  }

  suspend fun createEtiqueta(device: SimDevice): String? {
    val write =
        device
            .attempt(
                "create probe tag",
                device.inSession<EtiquetaRepository>().create("probe-tag-${++counter}"),
            )
            .valueOrNull()
    return (write as? EtiquetaWrite.Saved)?.etiqueta?.id
  }

  suspend fun deleteEtiqueta(device: SimDevice, id: String): Boolean =
      device.attempt("delete probe tag", device.inSession<EtiquetaRepository>().delete(id)) is
          Attempt.Done

  suspend fun createCategoria(device: SimDevice): String? {
    val write =
        device
            .attempt(
                "create probe categoria",
                device
                    .inSession<CategoriaRepository>()
                    .create(
                        CategoriaDraft(
                            "probe-cat-${++counter}",
                            CategoryIcon.entries.first(),
                            CategoryTint.BLUE,
                            null,
                        )
                    ),
            )
            .valueOrNull()
    return (write as? CategoriaWrite.Saved)?.categoria?.id
  }

  suspend fun deleteCategoria(device: SimDevice, id: String): Boolean =
      device.attempt(
          "delete probe categoria",
          device.inSession<CategoriaRepository>().delete(id),
      ) is Attempt.Done

  suspend fun createPresupuesto(device: SimDevice, categoria: String, moneda: Moneda): Boolean {
    val write =
        device
            .attempt(
                "create probe presupuesto",
                device
                    .inSession<PresupuestoRepository>()
                    .create(categoria, Money(PROBE_MINOR, moneda), todayOf(device)),
            )
            .valueOrNull()
    return write is PresupuestoWrite.Saved
  }

  suspend fun deleteCuentaById(device: SimDevice, id: String): Boolean =
      device.attempt("delete probe cuenta", device.inSession<CuentaRepository>().delete(id)).let {
        it is Attempt.Done && it.value == CuentaDelete.Deleted
      }

  suspend fun archiveCuentaById(device: SimDevice, id: String, archived: Boolean = true): Boolean =
      device
          .attempt(
              "archive probe cuenta",
              device.inSession<CuentaRepository>().setArchivada(id, archived),
          )
          .let { it is Attempt.Done && it.value == CuentaArchive.Updated }

  fun categorias(device: SimDevice): List<CategoriaRow> = device.live<CategoriaRow>()

  fun presupuestos(device: SimDevice): List<PresupuestoRow> = device.live<PresupuestoRow>()

  fun movimientoTags(device: SimDevice, movimientoId: String): List<String> =
      rows(device)
          .firstOrNull { it.key.id == movimientoId && it.root is MovimientoRow }
          ?.children
          ?.filterIsInstance<MovimientoEtiquetaRow>()
          ?.map { it.etiquetaId }
          .orEmpty()
}
