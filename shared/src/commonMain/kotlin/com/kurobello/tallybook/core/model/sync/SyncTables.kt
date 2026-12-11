package com.kurobello.tallybook.core.model.sync

import kotlinx.serialization.KSerializer

/** A synced table: its name, its row serializer and, for a child table, the root that owns it. */
sealed class SyncTable<R : SyncRow>(
    val name: String,
    val serializer: KSerializer<R>,
    val parent: SyncTable<*>? = null,
) {
  val isRoot: Boolean
    get() = parent == null
}

/** Every synced table; a table missing here fails the schema coverage test. */
object SyncTables {
  data object Movimiento : SyncTable<MovimientoRow>("movimiento", MovimientoRow.serializer())

  data object MovimientoEtiqueta :
      SyncTable<MovimientoEtiquetaRow>(
          "movimiento_etiqueta",
          MovimientoEtiquetaRow.serializer(),
          parent = Movimiento,
      )

  data object Categoria : SyncTable<CategoriaRow>("categoria", CategoriaRow.serializer())

  data object Etiqueta : SyncTable<EtiquetaRow>("etiqueta", EtiquetaRow.serializer())

  data object Cuenta : SyncTable<CuentaRow>("cuenta", CuentaRow.serializer())

  data object Transferencia :
      SyncTable<TransferenciaRow>("transferencia", TransferenciaRow.serializer())

  data object Recurrencia : SyncTable<RecurrenciaRow>("recurrencia", RecurrenciaRow.serializer())

  data object RecurrenciaEtiqueta :
      SyncTable<RecurrenciaEtiquetaRow>(
          "recurrencia_etiqueta",
          RecurrenciaEtiquetaRow.serializer(),
          parent = Recurrencia,
      )

  data object Presupuesto : SyncTable<PresupuestoRow>("presupuesto", PresupuestoRow.serializer())

  data object CorreccionFrase :
      SyncTable<CorreccionFraseRow>("correccion_frase", CorreccionFraseRow.serializer())

  data object DatasetPreference :
      SyncTable<DatasetPreferenceRow>("dataset_preference", DatasetPreferenceRow.serializer())

  val all: List<SyncTable<*>> =
      listOf(
          Movimiento,
          MovimientoEtiqueta,
          Categoria,
          Etiqueta,
          Cuenta,
          Transferencia,
          Recurrencia,
          RecurrenciaEtiqueta,
          Presupuesto,
          CorreccionFrase,
          DatasetPreference,
      )

  val roots: List<SyncTable<*>> = all.filter { it.isRoot }

  val children: List<SyncTable<*>> = all.filterNot { it.isRoot }

  fun byName(name: String): SyncTable<*>? = all.firstOrNull { it.name == name }
}
