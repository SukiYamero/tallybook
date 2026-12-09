package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaEtiquetaRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild

private const val ARCHIVED = 1L
private const val ACTIVE = 0L

/**
 * What the repairs read from the merged rows. Everything is a subset the rules decide on, so the
 * database only returns rows a rule may act on: [cuentas] is every cuenta (the last-active rule
 * needs the whole set), the other fields are narrowed by the queries in `SyncRepair.sq`.
 */
internal data class RepairInput(
    val cuentas: List<CuentaRow>,
    /** Ids among the tombstoned [cuentas] that a live movimiento or transferencia references. */
    val tombstonedCuentaIdsInUse: Set<String>,
    /** Tombstoned categorías that a live movimiento or presupuesto references. */
    val tombstonedCategoriasInUse: List<CategoriaRow>,
    val tombstonedEtiquetaIds: Set<String>,
    /** Live movimiento and recurrencia aggregates with a link to a tombstoned etiqueta. */
    val linkedAggregates: List<SyncAggregate>,
    /** Live presupuestos that share their `(categoria, moneda)` with another live one. */
    val sharedPresupuestos: List<PresupuestoRow>,
)

/**
 * One rewrite a rule decided on, from the row as the merge left it. It holds no stamp: the caller
 * stamps each repair when it writes, so the plan is a pure function of the rows and two devices
 * plan the same content.
 */
internal sealed interface Repair {
  val key: AggregateKey

  fun stampedWith(stamp: ChangeStamp): SyncAggregate
}

/** Un-tombstones [before] (a no-op for a live row) and sets its archived flag. */
internal data class CuentaRepair(val before: CuentaRow, val archivada: Long) : Repair {
  override val key: AggregateKey
    get() = before.key

  override fun stampedWith(stamp: ChangeStamp): SyncAggregate =
      SyncAggregate.of(
          before.copy(archivada = archivada, updatedAt = stamp.value, deletedAt = null)
      )
}

internal data class CategoriaRevive(val before: CategoriaRow) : Repair {
  override val key: AggregateKey
    get() = before.key

  override fun stampedWith(stamp: ChangeStamp): SyncAggregate =
      SyncAggregate.of(before.copy(oculta = 1, updatedAt = stamp.value, deletedAt = null))
}

/** Drops the links to [etiquetaIds] from a live aggregate and versions it with a new stamp. */
internal data class LinkRemoval(val before: SyncAggregate, val etiquetaIds: Set<String>) : Repair {
  override val key: AggregateKey
    get() = before.key

  override fun stampedWith(stamp: ChangeStamp): SyncAggregate {
    val restamped =
        when (val root = before.root) {
          is MovimientoRow -> root.copy(updatedAt = stamp.value)
          is RecurrenciaRow -> root.copy(updatedAt = stamp.value)
          else -> error("${root.key.table} has no etiqueta links")
        }
    return SyncAggregate.of(restamped, before.children.filterNot { it.etiquetaId in etiquetaIds })
  }
}

internal data class PresupuestoTombstone(val before: PresupuestoRow) : Repair {
  override val key: AggregateKey
    get() = before.key

  override fun stampedWith(stamp: ChangeStamp): SyncAggregate =
      SyncAggregate.of(before.copy(updatedAt = stamp.value, deletedAt = stamp.value))
}

private val SyncChild.etiquetaId: String
  get() =
      when (this) {
        is MovimientoEtiquetaRow -> etiquetaId
        is RecurrenciaEtiquetaRow -> etiquetaId
      }

/**
 * The invariants two devices can break together, as pure functions of the merged rows. Each rule
 * turns a deletion the local rules would have refused into the alternative they offer. The result
 * lists the rewrites in rule order, then key order; rules 1 to 4 read the rows as the merge left
 * them and rule 5 reads the cuentas as rule 1 leaves them, so nothing depends on which device runs
 * it or on what an earlier repair stamped: devices that repair concurrently write equal content
 * with different stamps, and the higher stamp wins everywhere.
 *
 * `SEED` rows are never rewritten and take no part in a choice among rows.
 */
internal object RepairRules {

  fun plan(input: RepairInput): List<Repair> =
      cuentaRepairs(input) +
          categoriaRepairs(input) +
          linkRepairs(input) +
          presupuestoRepairs(input)

  /**
   * Rule 1 revives, archived, every tombstoned cuenta a live movimiento or transferencia still
   * points at. Rule 5 keeps one usable cuenta: when no live cuenta would be active it unarchives
   * the highest-stamped live one, or, with none live at all (two devices each deleted a different
   * cuenta while the other was the last active), revives the highest-stamped tombstone active. The
   * choice compares the stamps the rows hold before any repair, including the rows rule 1 revives,
   * so it does not depend on the stamps the repairs are about to issue.
   */
  private fun cuentaRepairs(input: RepairInput): List<Repair> {
    val writable = input.cuentas.filter { it.updatedAt != ChangeStamp.SEED.value }
    val revived = writable.filter {
      it.deletedAt != null && it.id in input.tombstonedCuentaIdsInUse
    }
    val liveAfterRule1 =
        input.cuentas.filter { it.deletedAt == null }.map { it to it.archivada } +
            revived.map { it to ARCHIVED }
    val toActivate =
        when {
          liveAfterRule1.any { (_, archivada) -> archivada == ACTIVE } -> null
          liveAfterRule1.isNotEmpty() ->
              liveAfterRule1
                  .map { (cuenta, _) -> cuenta }
                  .filter { it.updatedAt != ChangeStamp.SEED.value }
                  .maxByOrNull { it.updatedAt }
          else -> writable.filter { it.deletedAt != null }.maxByOrNull { it.updatedAt }
        }
    val repairs =
        revived.map { CuentaRepair(it, if (it.id == toActivate?.id) ACTIVE else ARCHIVED) } +
            listOfNotNull(
                toActivate
                    ?.takeIf { active -> revived.none { it.id == active.id } }
                    ?.let { CuentaRepair(it, ACTIVE) }
            )
    return repairs.sortedBy { it.key }
  }

  /**
   * Rule 2: a tombstoned custom categoría still used by a live movimiento or presupuesto comes back
   * hidden. A live recurrencia pointing at a deleted categoría or cuenta is already a valid state
   * and is left alone.
   */
  private fun categoriaRepairs(input: RepairInput): List<Repair> =
      input.tombstonedCategoriasInUse
          .filter {
            it.deletedAt != null &&
                it.origen == CategoriaOrigen.USUARIO.storageKey &&
                it.updatedAt != ChangeStamp.SEED.value
          }
          .sortedBy { it.id }
          .map { CategoriaRevive(it) }

  /** Rule 3: deleting an etiqueta unlinks it locally, so a link another device added goes too. */
  private fun linkRepairs(input: RepairInput): List<Repair> =
      input.linkedAggregates
          .filter { it.root.deletedAt == null && it.stamp != ChangeStamp.SEED }
          .sortedBy { it.key }
          .mapNotNull { aggregate ->
            val dead =
                aggregate.children
                    .map { it.etiquetaId }
                    .filter { it in input.tombstonedEtiquetaIds }
            if (dead.isEmpty()) null else LinkRemoval(aggregate, dead.toSet())
          }

  /** Rule 4: of the live presupuestos of one `(categoria, moneda)` the highest stamp stays. */
  private fun presupuestoRepairs(input: RepairInput): List<Repair> =
      input.sharedPresupuestos
          .filter { it.deletedAt == null && it.updatedAt != ChangeStamp.SEED.value }
          .groupBy { it.categoriaId to it.moneda }
          .values
          .flatMap { group ->
            val keeper = group.maxBy { it.updatedAt }
            group.filter { it.id != keeper.id }
          }
          .sortedBy { it.id }
          .map { PresupuestoTombstone(it) }
}
