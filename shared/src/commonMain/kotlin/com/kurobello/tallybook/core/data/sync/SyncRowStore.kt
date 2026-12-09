package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.database.Movimiento_etiqueta as StoredMovimientoEtiqueta
import com.kurobello.tallybook.core.database.Recurrencia_etiqueta as StoredRecurrenciaEtiqueta
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaEtiquetaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncRow
import com.kurobello.tallybook.core.model.sync.SyncTable
import com.kurobello.tallybook.core.model.sync.SyncTables

private val childTablesByRoot: Map<String, List<String>> =
    SyncTables.children.groupBy({ checkNotNull(it.parent).name }, { it.name })

private fun StoredMovimientoEtiqueta.toSyncRow(): MovimientoEtiquetaRow =
    MovimientoEtiquetaRow(parentId = movimiento_id, etiquetaId = etiqueta_id, posicion = posicion)

private fun StoredRecurrenciaEtiqueta.toSyncRow(): RecurrenciaEtiquetaRow =
    RecurrenciaEtiquetaRow(parentId = recurrencia_id, etiquetaId = etiqueta_id, posicion = posicion)

/**
 * Groups [children] under their [roots], each root with the children of its own tables. Both must
 * come from the same snapshot; a child whose root is absent is dropped, since an aggregate without
 * its root is not publishable.
 */
internal fun groupAggregates(
    roots: List<SyncRoot>,
    children: List<SyncChild>,
): List<SyncAggregate> {
  val childrenByOwner = children.groupBy { it.key.table to it.parentId }
  return roots
      .sortedBy { it.key }
      .map { root ->
        val owned =
            childTablesByRoot[root.key.table].orEmpty().flatMap { table ->
              childrenByOwner[table to root.key.id].orEmpty()
            }
        SyncAggregate.of(root, owned)
      }
}

/** Every row of [table], ordered by id (children by parent id, then etiqueta id). */
internal fun TallybookDatabase.selectAllRaw(table: SyncTable<*>): List<SyncRow> =
    when (table) {
      SyncTables.Movimiento ->
          movimientoQueries.selectAllMovimientoRawOrdered().executeAsList().map { it.toSyncRow() }
      SyncTables.MovimientoEtiqueta ->
          movimientoQueries.selectAllMovimientoEtiquetaRawOrdered().executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.Categoria ->
          categoriaQueries.selectAllCategoriaRawOrdered().executeAsList().map { it.toSyncRow() }
      SyncTables.Etiqueta ->
          etiquetaQueries.selectAllEtiquetaRawOrdered().executeAsList().map { it.toSyncRow() }
      SyncTables.Cuenta ->
          cuentaQueries.selectAllCuentaRawOrdered().executeAsList().map { it.toSyncRow() }
      SyncTables.Transferencia ->
          transferenciaQueries.selectAllTransferenciaRawOrdered().executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.Recurrencia ->
          recurrenciaQueries.selectAllRecurrenciaRawOrdered().executeAsList().map { it.toSyncRow() }
      SyncTables.RecurrenciaEtiqueta ->
          recurrenciaQueries.selectAllRecurrenciaEtiquetaRawOrdered().executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.Presupuesto ->
          presupuestoQueries.selectAllPresupuestoRawOrdered().executeAsList().map { it.toSyncRow() }
      SyncTables.CorreccionFrase ->
          correccionFraseQueries.selectAllCorreccionFraseRawOrdered().executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.DatasetPreference ->
          datasetPreferenceQueries.selectAllDatasetPreferenceRawOrdered().executeAsList().map {
            it.toSyncRow()
          }
    }

/**
 * The rows of [table] with these ids, ordered like [selectAllRaw]; for a child table [ids] are the
 * ids of its roots, so the result is every child of those roots.
 */
internal fun TallybookDatabase.selectRawByIds(
    table: SyncTable<*>,
    ids: Collection<String>,
): List<SyncRow> =
    when (table) {
      SyncTables.Movimiento ->
          movimientoQueries.selectMovimientoRawByIds(ids).executeAsList().map { it.toSyncRow() }
      SyncTables.MovimientoEtiqueta ->
          movimientoQueries.selectMovimientoEtiquetaRawByIds(ids).executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.Categoria ->
          categoriaQueries.selectCategoriaRawByIds(ids).executeAsList().map { it.toSyncRow() }
      SyncTables.Etiqueta ->
          etiquetaQueries.selectEtiquetaRawByIds(ids).executeAsList().map { it.toSyncRow() }
      SyncTables.Cuenta ->
          cuentaQueries.selectCuentaRawByIds(ids).executeAsList().map { it.toSyncRow() }
      SyncTables.Transferencia ->
          transferenciaQueries.selectTransferenciaRawByIds(ids).executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.Recurrencia ->
          recurrenciaQueries.selectRecurrenciaRawByIds(ids).executeAsList().map { it.toSyncRow() }
      SyncTables.RecurrenciaEtiqueta ->
          recurrenciaQueries.selectRecurrenciaEtiquetaRawByIds(ids).executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.Presupuesto ->
          presupuestoQueries.selectPresupuestoRawByIds(ids).executeAsList().map { it.toSyncRow() }
      SyncTables.CorreccionFrase ->
          correccionFraseQueries.selectCorreccionFraseRawByIds(ids).executeAsList().map {
            it.toSyncRow()
          }
      SyncTables.DatasetPreference ->
          datasetPreferenceQueries.selectDatasetPreferenceRawByIds(ids).executeAsList().map {
            it.toSyncRow()
          }
    }

internal fun TallybookDatabase.deleteAllRaw(table: SyncTable<*>) {
  when (table) {
    SyncTables.Movimiento -> movimientoQueries.deleteAllMovimiento()
    SyncTables.MovimientoEtiqueta -> movimientoQueries.deleteAllMovimientoEtiqueta()
    SyncTables.Categoria -> categoriaQueries.deleteAllCategoria()
    SyncTables.Etiqueta -> etiquetaQueries.deleteAllEtiqueta()
    SyncTables.Cuenta -> cuentaQueries.deleteAllCuenta()
    SyncTables.Transferencia -> transferenciaQueries.deleteAllTransferencia()
    SyncTables.Recurrencia -> recurrenciaQueries.deleteAllRecurrencia()
    SyncTables.RecurrenciaEtiqueta -> recurrenciaQueries.deleteAllRecurrenciaEtiqueta()
    SyncTables.Presupuesto -> presupuestoQueries.deleteAllPresupuesto()
    SyncTables.CorreccionFrase -> correccionFraseQueries.deleteAllCorreccionFrase()
    SyncTables.DatasetPreference -> datasetPreferenceQueries.deleteAllDatasetPreference()
  }
}

/** Replaces the children of one root with [children], which must all belong to [table]. */
internal fun TallybookDatabase.replaceChildrenRaw(
    table: SyncTable<*>,
    rootId: String,
    children: List<SyncChild>,
) {
  transaction {
    when (table) {
      SyncTables.MovimientoEtiqueta -> movimientoQueries.deleteMovimientoEtiquetaOf(rootId)
      SyncTables.RecurrenciaEtiqueta -> recurrenciaQueries.deleteRecurrenciaEtiquetaOf(rootId)
      else -> error("${table.name} has no children")
    }
    children.forEach { insertChildRaw(it) }
  }
}

/** Every aggregate of the dataset, read in one transaction so roots and children agree. */
internal fun TallybookDatabase.selectAllAggregates(): List<SyncAggregate> = transactionWithResult {
  val roots = SyncTables.roots.flatMap { selectAllRaw(it) }.filterIsInstance<SyncRoot>()
  val children = SyncTables.children.flatMap { selectAllRaw(it) }.filterIsInstance<SyncChild>()
  groupAggregates(roots, children)
}

/** Writes the root and replaces its children in every child table, stamps untouched. */
internal fun TallybookDatabase.upsertAggregateRaw(aggregate: SyncAggregate) {
  transaction {
    upsertRaw(aggregate.root)
    childTablesByRoot[aggregate.key.table].orEmpty().forEach { name ->
      val table = checkNotNull(SyncTables.byName(name))
      replaceChildrenRaw(
          table,
          aggregate.key.id,
          aggregate.children.filter { it.key.table == name },
      )
    }
  }
}

private fun TallybookDatabase.insertChildRaw(child: SyncChild) {
  when (child) {
    is MovimientoEtiquetaRow ->
        movimientoQueries.insertMovimientoEtiquetaRaw(
            child.parentId,
            child.etiquetaId,
            child.posicion,
        )
    is RecurrenciaEtiquetaRow ->
        recurrenciaQueries.insertRecurrenciaEtiquetaRaw(
            child.parentId,
            child.etiquetaId,
            child.posicion,
        )
  }
}
