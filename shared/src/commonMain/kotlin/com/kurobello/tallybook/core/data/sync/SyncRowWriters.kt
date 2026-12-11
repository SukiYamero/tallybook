package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CorreccionFraseRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.TransferenciaRow

/** Writes a root row with its stamps untouched, replacing any row with the same id. */
internal fun TallybookDatabase.upsertRaw(row: SyncRoot) {
  when (row) {
    is MovimientoRow -> upsert(row)
    is CategoriaRow -> upsert(row)
    is EtiquetaRow -> upsert(row)
    is CuentaRow -> upsert(row)
    is TransferenciaRow -> upsert(row)
    is RecurrenciaRow -> upsert(row)
    is PresupuestoRow -> upsert(row)
    is CorreccionFraseRow -> upsert(row)
    is DatasetPreferenceRow -> upsert(row)
  }
}

private fun TallybookDatabase.upsert(row: MovimientoRow) {
  movimientoQueries.upsertMovimientoRaw(
      id = row.id,
      tipo = row.tipo,
      monto_minor = row.montoMinor,
      fecha = row.fecha,
      descripcion = row.descripcion,
      created_at = row.createdAt,
      titulo = row.titulo,
      categoria_id = row.categoriaId,
      cuenta_id = row.cuentaId,
      medio_pago = row.medioPago,
      recurrencia_id = row.recurrenciaId,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: CategoriaRow) {
  categoriaQueries.upsertCategoriaRaw(
      id = row.id,
      nombre = row.nombre,
      padre_id = row.padreId,
      icono = row.icono,
      color = row.color,
      descripcion = row.descripcion,
      origen = row.origen,
      oculta = row.oculta,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: EtiquetaRow) {
  etiquetaQueries.upsertEtiquetaRaw(
      id = row.id,
      nombre = row.nombre,
      descripcion = row.descripcion,
      created_at = row.createdAt,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: CuentaRow) {
  cuentaQueries.upsertCuentaRaw(
      id = row.id,
      nombre = row.nombre,
      tipo = row.tipo,
      moneda = row.moneda,
      saldo_inicial_minor = row.saldoInicialMinor,
      dia_corte = row.diaCorte,
      color = row.color,
      archivada = row.archivada,
      created_at = row.createdAt,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: TransferenciaRow) {
  transferenciaQueries.upsertTransferenciaRaw(
      id = row.id,
      cuenta_origen_id = row.cuentaOrigenId,
      cuenta_destino_id = row.cuentaDestinoId,
      monto_origen_minor = row.montoOrigenMinor,
      monto_destino_minor = row.montoDestinoMinor,
      fecha = row.fecha,
      descripcion = row.descripcion,
      created_at = row.createdAt,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: RecurrenciaRow) {
  recurrenciaQueries.upsertRecurrenciaRaw(
      id = row.id,
      tipo = row.tipo,
      monto_minor = row.montoMinor,
      titulo = row.titulo,
      descripcion = row.descripcion,
      categoria_id = row.categoriaId,
      cuenta_id = row.cuentaId,
      medio_pago = row.medioPago,
      frecuencia = row.frecuencia,
      fecha_ancla = row.fechaAncla,
      proxima_fecha = row.proximaFecha,
      created_at = row.createdAt,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: PresupuestoRow) {
  presupuestoQueries.upsertPresupuestoRaw(
      id = row.id,
      categoria_id = row.categoriaId,
      moneda = row.moneda,
      monto_minor = row.montoMinor,
      created_at = row.createdAt,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: CorreccionFraseRow) {
  correccionFraseQueries.upsertCorreccionFraseRaw(
      id = row.id,
      origen = row.origen,
      palabras = row.palabras,
      campo = row.campo,
      leido = row.leido,
      propuesto = row.propuesto,
      guardado = row.guardado,
      created_at = row.createdAt,
      updated_at = row.updatedAt,
      deleted_at = row.deletedAt,
  )
}

private fun TallybookDatabase.upsert(row: DatasetPreferenceRow) {
  datasetPreferenceQueries.upsertDatasetPreferenceRaw(
      id = row.id,
      moneda_principal = row.monedaPrincipal,
      updated_at = row.updatedAt,
  )
}
