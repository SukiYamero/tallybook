package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncRow
import com.kurobello.tallybook.core.model.sync.SyncTable
import com.kurobello.tallybook.core.model.sync.SyncTables

private const val LOOKUP_CHUNK = 400

/**
 * Applies the [RepairRules] to the merged database. Call it inside the apply transaction, after the
 * clock observed every merged stamp, so each repair's stamp is above everything merged; the keys it
 * writes stay in the outbox and publish as an ordinary change file.
 *
 * A repair's rewrite carries a newer stamp than anything merged, so it beats an older concurrent
 * edit of the same row. That is deliberate: the edit it overrides is the one that produced the
 * broken state.
 *
 * Repairs see the rows applied so far. If listing lag hides a file, a repair may revive a row that
 * a later file would have left deleted; the next deletion of that row settles it.
 */
internal object SyncRepairs {

  /** Runs every rule once and returns how many rows it rewrote; `0` writes nothing. */
  fun run(database: TallybookDatabase, clock: ChangeClock): Int = database.transactionWithResult {
    val repairs = RepairRules.plan(database.readRepairInput())
    repairs.forEach { database.upsertAggregateRaw(it.stampedWith(clock.next())) }
    repairs.size
  }
}

private fun TallybookDatabase.readRepairInput(): RepairInput {
  val queries = syncRepairQueries
  val tombstonedCategoriaIds = queries.selectTombstonedUserCategoriaIdsInUse().executeAsList()
  val presupuestoIds = queries.selectLivePresupuestoIdsSharingCategoriaMoneda().executeAsList()
  return RepairInput(
      cuentas = selectAllRaw(SyncTables.Cuenta).filterIsInstance<CuentaRow>(),
      tombstonedCuentaIdsInUse = queries.selectTombstonedCuentaIdsInUse().executeAsList().toSet(),
      tombstonedCategoriasInUse =
          rowsByIds(SyncTables.Categoria, tombstonedCategoriaIds).filterIsInstance<CategoriaRow>(),
      tombstonedEtiquetaIds = queries.selectTombstonedEtiquetaIds().executeAsList().toSet(),
      linkedAggregates =
          aggregatesByIds(
              SyncTables.Movimiento,
              queries.selectLiveMovimientoIdsLinkedToTombstonedEtiqueta().executeAsList(),
          ) +
              aggregatesByIds(
                  SyncTables.Recurrencia,
                  queries.selectLiveRecurrenciaIdsLinkedToTombstonedEtiqueta().executeAsList(),
              ),
      sharedPresupuestos =
          rowsByIds(SyncTables.Presupuesto, presupuestoIds).filterIsInstance<PresupuestoRow>(),
  )
}

private fun TallybookDatabase.rowsByIds(table: SyncTable<*>, ids: List<String>): List<SyncRow> =
    ids.chunked(LOOKUP_CHUNK).flatMap { selectRawByIds(table, it) }

private fun TallybookDatabase.aggregatesByIds(
    root: SyncTable<*>,
    ids: List<String>,
): List<SyncAggregate> {
  val childTables = SyncTables.children.filter { it.parent == root }
  return groupAggregates(
      rowsByIds(root, ids).filterIsInstance<SyncRoot>(),
      childTables.flatMap { rowsByIds(it, ids) }.filterIsInstance<SyncChild>(),
  )
}
