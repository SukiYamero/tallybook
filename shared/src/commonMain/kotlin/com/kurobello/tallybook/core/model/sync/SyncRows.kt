package com.kurobello.tallybook.core.model.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One row of a synced table exactly as stored: text stamps, minor units as `Long`, ISO civil dates
 * as text, 0/1 flags as `Long`. Nothing is parsed here, so a value an older or newer app wrote
 * survives a round trip until decode validation rejects it.
 */
sealed interface SyncRow {
  val key: AggregateKey
}

/** A row of a stamped table: the root of an aggregate. */
sealed interface SyncRoot : SyncRow {
  val updatedAt: String
  val deletedAt: String?
}

/** A row owned by a root; it carries no stamp, the root's stamp versions it. */
sealed interface SyncChild : SyncRow {
  val parentId: String
}

@Serializable
data class MovimientoRow(
    val id: String,
    val tipo: String,
    @SerialName("monto_minor") val montoMinor: Long,
    val fecha: String,
    val descripcion: String?,
    @SerialName("created_at") val createdAt: String,
    val titulo: String?,
    @SerialName("categoria_id") val categoriaId: String,
    @SerialName("cuenta_id") val cuentaId: String,
    @SerialName("medio_pago") val medioPago: String,
    @SerialName("recurrencia_id") val recurrenciaId: String?,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Movimiento.name, id)
}

@Serializable
data class MovimientoEtiquetaRow(
    @SerialName("movimiento_id") override val parentId: String,
    @SerialName("etiqueta_id") val etiquetaId: String,
    val posicion: Long,
) : SyncChild {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.MovimientoEtiqueta.name, "$parentId:$etiquetaId")
}

@Serializable
data class CategoriaRow(
    val id: String,
    val nombre: String,
    @SerialName("padre_id") val padreId: String?,
    val icono: String,
    val color: String,
    val descripcion: String?,
    val origen: String,
    val oculta: Long,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Categoria.name, id)
}

@Serializable
data class EtiquetaRow(
    val id: String,
    val nombre: String,
    val descripcion: String?,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Etiqueta.name, id)
}

@Serializable
data class CuentaRow(
    val id: String,
    val nombre: String,
    val tipo: String,
    val moneda: String,
    @SerialName("saldo_inicial_minor") val saldoInicialMinor: Long,
    @SerialName("dia_corte") val diaCorte: Long?,
    val color: String,
    val archivada: Long,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Cuenta.name, id)
}

@Serializable
data class TransferenciaRow(
    val id: String,
    @SerialName("cuenta_origen_id") val cuentaOrigenId: String,
    @SerialName("cuenta_destino_id") val cuentaDestinoId: String,
    @SerialName("monto_origen_minor") val montoOrigenMinor: Long,
    @SerialName("monto_destino_minor") val montoDestinoMinor: Long,
    val fecha: String,
    val descripcion: String?,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Transferencia.name, id)
}

@Serializable
data class RecurrenciaRow(
    val id: String,
    val tipo: String,
    @SerialName("monto_minor") val montoMinor: Long,
    val titulo: String?,
    val descripcion: String?,
    @SerialName("categoria_id") val categoriaId: String,
    @SerialName("cuenta_id") val cuentaId: String,
    @SerialName("medio_pago") val medioPago: String,
    val frecuencia: String,
    @SerialName("fecha_ancla") val fechaAncla: String,
    @SerialName("proxima_fecha") val proximaFecha: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Recurrencia.name, id)
}

@Serializable
data class RecurrenciaEtiquetaRow(
    @SerialName("recurrencia_id") override val parentId: String,
    @SerialName("etiqueta_id") val etiquetaId: String,
    val posicion: Long,
) : SyncChild {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.RecurrenciaEtiqueta.name, "$parentId:$etiquetaId")
}

@Serializable
data class PresupuestoRow(
    val id: String,
    @SerialName("categoria_id") val categoriaId: String,
    val moneda: String,
    @SerialName("monto_minor") val montoMinor: Long,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.Presupuesto.name, id)
}

@Serializable
data class CorreccionFraseRow(
    val id: String,
    val origen: String,
    val palabras: String,
    val campo: String,
    val leido: String?,
    val propuesto: String?,
    val guardado: String?,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") override val updatedAt: String,
    @SerialName("deleted_at") override val deletedAt: String?,
) : SyncRoot {
  override val key: AggregateKey
    get() = AggregateKey(SyncTables.CorreccionFrase.name, id)
}

/** The single `dataset_preference` row; the table has no tombstones. */
@Serializable
data class DatasetPreferenceRow(
    val id: Long,
    @SerialName("moneda_principal") val monedaPrincipal: String,
    @SerialName("updated_at") override val updatedAt: String,
) : SyncRoot {
  override val deletedAt: String?
    get() = null

  override val key: AggregateKey
    get() = AggregateKey(SyncTables.DatasetPreference.name, id.toString())
}
