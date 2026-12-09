package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.sync.SyncValueChecks.constraint
import com.kurobello.tallybook.core.data.sync.SyncValueChecks.date
import com.kurobello.tallybook.core.data.sync.SyncValueChecks.first
import com.kurobello.tallybook.core.data.sync.SyncValueChecks.flag
import com.kurobello.tallybook.core.data.sync.SyncValueChecks.instant
import com.kurobello.tallybook.core.data.sync.SyncValueChecks.known
import com.kurobello.tallybook.core.data.sync.SyncValueChecks.stamp
import com.kurobello.tallybook.core.model.CampoCorreccion
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Frecuencia
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.OrigenFrase
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CorreccionFraseRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaEtiquetaRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncRow
import com.kurobello.tallybook.core.model.sync.TransferenciaRow

/**
 * Checks a decoded row against what the schema would accept and what this app can map. An enum-like
 * value this app does not know is [SyncDecodeError.UpdateRequired]: a newer app wrote it, and the
 * mappers would throw on it.
 */
internal object SyncRowValidation {
  private val tipos = TipoMovimiento.entries.map { it.name }.toSet()
  private val mediosPago = MedioPago.entries.map { it.name }.toSet()
  private val frecuencias = Frecuencia.entries.map { it.name }.toSet()
  private val tiposCuenta = TipoCuenta.entries.map { it.name }.toSet()
  private val monedas = Moneda.entries.map { it.name }.toSet()
  private val origenesCategoria = CategoriaOrigen.entries.map { it.storageKey }.toSet()
  private val iconos = CategoryIcon.entries.map { it.storageKey }.toSet()
  private val colores = CategoryTint.entries.map { it.storageKey }.toSet()
  private val origenesFrase = OrigenFrase.entries.map { it.name }.toSet()
  private val camposCorreccion = CampoCorreccion.entries.map { it.name }.toSet()

  private const val MIN_DIA_CORTE = 1L
  private const val MAX_DIA_CORTE = 31L
  private const val PREFERENCE_ID = 1L

  fun error(row: SyncRow): SyncDecodeError? =
      (row as? SyncRoot)?.let(::stampError)
          ?: when (row) {
            is MovimientoRow -> movimiento(row)
            is CategoriaRow -> categoria(row)
            is EtiquetaRow -> instant(row.createdAt)
            is CuentaRow -> cuenta(row)
            is TransferenciaRow -> transferencia(row)
            is RecurrenciaRow -> recurrencia(row)
            is PresupuestoRow -> presupuesto(row)
            is CorreccionFraseRow -> correccion(row)
            is DatasetPreferenceRow ->
                first(known(row.monedaPrincipal, monedas), constraint(row.id == PREFERENCE_ID))
            is MovimientoEtiquetaRow,
            is RecurrenciaEtiquetaRow -> null
          }

  private fun movimiento(row: MovimientoRow) =
      first(
          known(row.tipo, tipos),
          known(row.medioPago, mediosPago),
          instant(row.createdAt),
          date(row.fecha),
      )

  private fun categoria(row: CategoriaRow) =
      first(
          known(row.origen, origenesCategoria),
          known(row.icono, iconos),
          known(row.color, colores),
          flag(row.oculta),
      )

  private fun cuenta(row: CuentaRow) =
      first(
          known(row.tipo, tiposCuenta),
          known(row.moneda, monedas),
          known(row.color, colores),
          flag(row.archivada),
          instant(row.createdAt),
          constraint(row.diaCorte == null || row.diaCorte in MIN_DIA_CORTE..MAX_DIA_CORTE),
      )

  private fun transferencia(row: TransferenciaRow) =
      first(
          instant(row.createdAt),
          date(row.fecha),
          constraint(row.montoOrigenMinor > 0 && row.montoDestinoMinor > 0),
          constraint(row.cuentaOrigenId != row.cuentaDestinoId),
      )

  private fun recurrencia(row: RecurrenciaRow) =
      first(
          known(row.tipo, tipos),
          known(row.medioPago, mediosPago),
          known(row.frecuencia, frecuencias),
          instant(row.createdAt),
          date(row.fechaAncla),
          date(row.proximaFecha),
          constraint(row.montoMinor > 0),
      )

  private fun presupuesto(row: PresupuestoRow) =
      first(known(row.moneda, monedas), instant(row.createdAt), constraint(row.montoMinor > 0))

  private fun correccion(row: CorreccionFraseRow) =
      first(
          known(row.origen, origenesFrase),
          known(row.campo, camposCorreccion),
          instant(row.createdAt),
      )

  private fun stampError(root: SyncRoot): SyncDecodeError? =
      first(stamp(root.updatedAt), root.deletedAt?.let(::stamp))
}
