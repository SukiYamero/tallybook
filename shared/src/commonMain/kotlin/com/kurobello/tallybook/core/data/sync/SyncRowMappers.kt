package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.database.Categoria as StoredCategoria
import com.kurobello.tallybook.core.database.Correccion_frase as StoredCorreccionFrase
import com.kurobello.tallybook.core.database.Cuenta as StoredCuenta
import com.kurobello.tallybook.core.database.Dataset_preference as StoredDatasetPreference
import com.kurobello.tallybook.core.database.Etiqueta as StoredEtiqueta
import com.kurobello.tallybook.core.database.Movimiento as StoredMovimiento
import com.kurobello.tallybook.core.database.Presupuesto as StoredPresupuesto
import com.kurobello.tallybook.core.database.Recurrencia as StoredRecurrencia
import com.kurobello.tallybook.core.database.Transferencia as StoredTransferencia
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CorreccionFraseRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.TransferenciaRow

internal fun StoredMovimiento.toSyncRow(): MovimientoRow =
    MovimientoRow(
        id = id,
        tipo = tipo,
        montoMinor = monto_minor,
        fecha = fecha,
        descripcion = descripcion,
        createdAt = created_at,
        titulo = titulo,
        categoriaId = categoria_id,
        cuentaId = cuenta_id,
        medioPago = medio_pago,
        recurrenciaId = recurrencia_id,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredCategoria.toSyncRow(): CategoriaRow =
    CategoriaRow(
        id = id,
        nombre = nombre,
        padreId = padre_id,
        icono = icono,
        color = color,
        descripcion = descripcion,
        origen = origen,
        oculta = oculta,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredEtiqueta.toSyncRow(): EtiquetaRow =
    EtiquetaRow(
        id = id,
        nombre = nombre,
        descripcion = descripcion,
        createdAt = created_at,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredCuenta.toSyncRow(): CuentaRow =
    CuentaRow(
        id = id,
        nombre = nombre,
        tipo = tipo,
        moneda = moneda,
        saldoInicialMinor = saldo_inicial_minor,
        diaCorte = dia_corte,
        color = color,
        archivada = archivada,
        createdAt = created_at,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredTransferencia.toSyncRow(): TransferenciaRow =
    TransferenciaRow(
        id = id,
        cuentaOrigenId = cuenta_origen_id,
        cuentaDestinoId = cuenta_destino_id,
        montoOrigenMinor = monto_origen_minor,
        montoDestinoMinor = monto_destino_minor,
        fecha = fecha,
        descripcion = descripcion,
        createdAt = created_at,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredRecurrencia.toSyncRow(): RecurrenciaRow =
    RecurrenciaRow(
        id = id,
        tipo = tipo,
        montoMinor = monto_minor,
        titulo = titulo,
        descripcion = descripcion,
        categoriaId = categoria_id,
        cuentaId = cuenta_id,
        medioPago = medio_pago,
        frecuencia = frecuencia,
        fechaAncla = fecha_ancla,
        proximaFecha = proxima_fecha,
        createdAt = created_at,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredPresupuesto.toSyncRow(): PresupuestoRow =
    PresupuestoRow(
        id = id,
        categoriaId = categoria_id,
        moneda = moneda,
        montoMinor = monto_minor,
        createdAt = created_at,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredCorreccionFrase.toSyncRow(): CorreccionFraseRow =
    CorreccionFraseRow(
        id = id,
        origen = origen,
        palabras = palabras,
        campo = campo,
        leido = leido,
        propuesto = propuesto,
        guardado = guardado,
        createdAt = created_at,
        updatedAt = updated_at,
        deletedAt = deleted_at,
    )

internal fun StoredDatasetPreference.toSyncRow(): DatasetPreferenceRow =
    DatasetPreferenceRow(id = id, monedaPrincipal = moneda_principal, updatedAt = updated_at)
