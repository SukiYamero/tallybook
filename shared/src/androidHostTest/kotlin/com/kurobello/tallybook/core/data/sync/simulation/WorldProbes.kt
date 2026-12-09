package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val PROBE_MINOR = 4_321L
private const val PROBE_DAY = 4

/** Occurrences the confirming device gets ahead of the offline one, which is then behind. */
private const val STALE_AHEAD = 2

/** Random steps budget other categorias and currencies, so a probe's budget is always its own. */
private const val PROBE_CATEGORIA = "cat_cine"
private val PROBE_MONEDA = Moneda.MXN
private val DEFAULT_CASH = Cuenta.defaultCashId(Moneda.COP)

/**
 * The composite steps that build, between two devices, the conditions each merge repair needs:
 * random steps alone rarely do. A probe settles the world, cuts one device off, lets the two write
 * what the repair must reconcile, brings them back and reports whether the repaired state is what
 * both devices now hold, which is what a coverage guard counts. A probe that could not set its
 * conditions up (a device refused a step) reports `false`; it never fails the run, the invariants
 * do.
 */
internal class WorldProbes(
    private val world: SimWorld,
    private val actions: WorldActions,
    private val writes: WriteLog,
) {
  /**
   * Settling is a step that lets time pass: the clock guard may restamp a device's rows meanwhile,
   * and a probe's next write can overwrite one, so the log must see the new stamps in between.
   */
  private suspend fun pass(duration: Duration) {
    world.advance(duration)
    writes.recordAll(world)
  }

  private suspend fun settle(what: String) {
    world.settleToIdle(what) { writes.recordAll(world) }
    writes.recordAll(world)
  }

  /**
   * Leaves the world settled with the default cash active again, whether or not the probe ran to
   * its end (a kill can interrupt it): later steps and the final compaction write to that cuenta.
   */
  suspend fun restore() {
    world.restartKilled()
    settle("after the probe")
    val device = world.devices.first { it.isBooted && it.isGoogleOpen }
    if (actions.liveCuentas(device).any { it.id == DEFAULT_CASH && it.archivada != 0L }) {
      actions.archiveCuentaById(device, DEFAULT_CASH, archived = false)
      settle("the default cash is active again")
    }
  }

  suspend fun run(step: WorldStep.RepairProbe): Boolean {
    val first = world[step.device]
    val second = world[step.other]
    settle("before the ${step.repair} probe")
    return when (step.repair) {
      RepairKind.DeletedCuenta -> deletedCuenta(first, second)
      RepairKind.DeletedCategoria -> deletedCategoria(first, second)
      RepairKind.DeletedEtiqueta -> deletedEtiqueta(first, second)
      RepairKind.DuplicatePresupuesto -> duplicatePresupuesto(first, second)
      RepairKind.LastCuentas -> lastCuentas(first, second, step.variant)
    }
  }

  /**
   * [step.device] confirms two occurrences of a recurrencia while [step.other] is offline; the
   * other then confirms the first one, which its template still holds as pending, and reconnects.
   * Reports whether that confirm was behind one already confirmed and the devices agree afterwards
   * on when the template is next due.
   */
  suspend fun staleConfirm(step: WorldStep.StaleConfirmProbe): Boolean {
    val a = world[step.device]
    val b = world[step.other]
    settle("before the stale confirm probe")
    val id =
        actions.addRecurrencia(a, WorldStep.AddRecurrencia(a.index, step.minor, 0)) ?: return false
    settle("the probe recurrencia spreads")
    val template = actions.recurrencia(b, id) ?: return false
    b.setNetwork(false)
    repeat(STALE_AHEAD) { actions.recurrencia(a, id)?.let { actions.confirm(a, it, step.minor) } }
    a.backUpNow()
    pass(1.minutes)
    val stale = actions.confirm(b, template, step.minor + 1)
    reconnect(b)
    val due =
        world.devices
            .filter { it.isBooted && it.isGoogleOpen }
            .map { device -> actions.recurrencia(device, id)?.proximaFecha }
            .toSet()
    world.log.add("probe stale confirm: stale=$stale next due everywhere=$due")
    return stale && due.size == 1 && due.single() != null
  }

  private suspend fun reconnect(vararg devices: SimDevice) {
    devices.forEach { it.setNetwork(true) }
    pass(1.seconds)
    world.foregroundAll()
    pass(2.minutes)
    world.foregroundAll()
    settle("after the probe")
  }

  private fun pesos(device: SimDevice, except: String? = null): String? =
      actions
          .liveCuentas(device)
          .firstOrNull { it.archivada == 0L && it.moneda == Moneda.COP.name && it.id != except }
          ?.id

  private fun everywhere(condition: (SimDevice) -> Boolean): Boolean =
      world.devices.filter { it.isBooted && it.isGoogleOpen }.all(condition)

  private suspend fun deletedCuenta(a: SimDevice, b: SimDevice): Boolean {
    val cuenta = actions.createCuenta(a, Moneda.COP, "probe") ?: return false
    settle("the probe cuenta spreads")
    b.setNetwork(false)
    val origin = pesos(b, except = cuenta)
    val movimiento = actions.insertMovimiento(b, PROBE_MINOR, PROBE_DAY, cuenta)
    val transferencia = origin?.let { actions.transferencia(b, it, cuenta, PROBE_MINOR) }
    val deleted = actions.deleteCuentaById(a, cuenta)
    if (deleted) {
      a.backUpNow()
      pass(1.minutes)
    }
    reconnect(b)
    val repaired = everywhere { device -> actions.liveCuentas(device).any { it.id == cuenta } }
    world.log.add(
        "probe cuenta: movimiento=$movimiento transferencia=$transferencia deleted=$deleted " +
            "revived=$repaired"
    )
    return movimiento != null && transferencia != null && deleted && repaired
  }

  private suspend fun deletedCategoria(a: SimDevice, b: SimDevice): Boolean {
    val categoria = actions.createCategoria(a) ?: return false
    settle("the probe categoria spreads")
    b.setNetwork(false)
    val cuenta = pesos(b)
    val movimiento = cuenta?.let {
      actions.insertMovimiento(b, PROBE_MINOR, PROBE_DAY, it, categoria)
    }
    val budgeted = actions.createPresupuesto(b, categoria, Moneda.COP)
    val deleted = actions.deleteCategoria(a, categoria)
    if (deleted) {
      a.backUpNow()
      pass(1.minutes)
    }
    reconnect(b)
    return movimiento != null &&
        budgeted &&
        deleted &&
        everywhere { device -> actions.categorias(device).any { it.id == categoria } }
  }

  private suspend fun deletedEtiqueta(a: SimDevice, b: SimDevice): Boolean {
    val etiqueta = actions.createEtiqueta(a) ?: return false
    settle("the probe etiqueta spreads")
    b.setNetwork(false)
    val cuenta = pesos(b)
    val movimiento = cuenta?.let {
      actions.insertMovimiento(b, PROBE_MINOR, PROBE_DAY, it, etiquetaIds = listOf(etiqueta))
    }
    val deleted = actions.deleteEtiqueta(a, etiqueta)
    if (deleted) {
      a.backUpNow()
      pass(1.minutes)
    }
    reconnect(b)
    return movimiento != null &&
        deleted &&
        everywhere { device ->
          val rows = actions.rows(device)
          rows.any {
            val root = it.root
            root is EtiquetaRow && root.id == etiqueta && root.deletedAt != null
          } &&
              rows.any {
                val root = it.root
                root is MovimientoRow && root.id == movimiento && root.deletedAt == null
              } &&
              actions.movimientoTags(device, movimiento).none { it == etiqueta }
        }
  }

  private suspend fun duplicatePresupuesto(a: SimDevice, b: SimDevice): Boolean {
    a.setNetwork(false)
    b.setNetwork(false)
    val first = actions.createPresupuesto(a, PROBE_CATEGORIA, PROBE_MONEDA)
    val second = actions.createPresupuesto(b, PROBE_CATEGORIA, PROBE_MONEDA)
    reconnect(a, b)
    val live =
        world.devices
            .filter { it.isBooted && it.isGoogleOpen }
            .associate { device ->
              device.index to
                  actions.presupuestos(device).count {
                    it.categoriaId == PROBE_CATEGORIA && it.moneda == PROBE_MONEDA.name
                  }
            }
    world.log.add("probe presupuesto: created=$first/$second live per device=$live")
    return first && second && live.values.all { it == 1 }
  }

  private suspend fun lastCuentas(a: SimDevice, b: SimDevice, deleteOnB: Boolean): Boolean {
    val spare = actions.createCuenta(a, Moneda.COP, "last") ?: return false
    actions
        .liveCuentas(a)
        .filter { it.archivada == 0L && it.id != spare && it.id != DEFAULT_CASH }
        .forEach { actions.archiveCuentaById(a, it.id) }
    settle("down to the last two cuentas")
    a.setNetwork(false)
    b.setNetwork(false)
    val archivedCash = actions.archiveCuentaById(a, DEFAULT_CASH)
    val removedSpare =
        (deleteOnB && actions.deleteCuentaById(b, spare)) || actions.archiveCuentaById(b, spare)
    reconnect(a, b)
    val repaired = everywhere { device -> actions.liveCuentas(device).any { it.archivada == 0L } }
    return archivedCash && removedSpare && repaired
  }
}
