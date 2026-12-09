package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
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
import com.kurobello.tallybook.core.model.sync.SyncRow
import com.kurobello.tallybook.core.model.sync.SyncTables
import com.kurobello.tallybook.core.model.sync.TransferenciaRow

/**
 * Two rows per synced table: `b` fills every nullable column, `a` leaves them all null and carries
 * the `SEED` stamp, so a round trip proves nulls and stamps survive. Written in id order `b`, `a`
 * so ordering is exercised.
 */
internal object SyncRowSamples {
  private const val NODE = "0123456789abcdef"

  fun stamp(millis: Long, counter: Int = 0): String = ChangeStamp.of(millis, counter, NODE).value

  private val live = stamp(1_767_261_600_000, 1)
  private val deleted = stamp(1_767_261_700_000, 2)
  private val seed = ChangeStamp.SEED.value

  private val movimientos =
      listOf(
          MovimientoRow(
              id = "mov-b",
              tipo = "GASTO",
              montoMinor = 1_250_099,
              fecha = "2026-01-15",
              descripcion = "con Ana",
              createdAt = "2026-01-15T10:00:00.5Z",
              titulo = "almuerzo",
              categoriaId = "cat-b",
              cuentaId = "cue-b",
              medioPago = "CREDITO",
              recurrenciaId = "rec-b",
              updatedAt = live,
              deletedAt = deleted,
          ),
          MovimientoRow(
              id = "mov-a",
              tipo = "INGRESO",
              montoMinor = 0,
              fecha = "2026-02-01",
              descripcion = null,
              createdAt = "1970-01-01T00:00:00Z",
              titulo = null,
              categoriaId = "cat-a",
              cuentaId = "cue-a",
              medioPago = "EFECTIVO",
              recurrenciaId = null,
              updatedAt = seed,
              deletedAt = null,
          ),
      )

  private val categorias =
      listOf(
          CategoriaRow(
              id = "cat-b",
              nombre = "Comida",
              padreId = "cat-a",
              icono = "UTENSILS",
              color = "EMERALD",
              descripcion = "Mercado",
              origen = "usuario",
              oculta = 1,
              updatedAt = live,
              deletedAt = deleted,
          ),
          CategoriaRow(
              id = "cat-a",
              nombre = "Hogar",
              padreId = null,
              icono = "HOME",
              color = "BLUE",
              descripcion = null,
              origen = "sistema",
              oculta = 0,
              updatedAt = seed,
              deletedAt = null,
          ),
      )

  private val etiquetas =
      listOf(
          EtiquetaRow("tag-b", "Viaje", "Vacaciones", "2026-01-01T00:00:00Z", live, deleted),
          EtiquetaRow("tag-a", "Casa", null, "2026-01-02T00:00:00Z", seed, null),
      )

  private val cuentas =
      listOf(
          CuentaRow(
              id = "cue-b",
              nombre = "Visa",
              tipo = "CREDITO",
              moneda = "USD",
              saldoInicialMinor = -500,
              diaCorte = 31,
              color = "PURPLE",
              archivada = 1,
              createdAt = "2026-01-01T00:00:00Z",
              updatedAt = live,
              deletedAt = deleted,
          ),
          CuentaRow(
              id = "cue-a",
              nombre = "Efectivo",
              tipo = "EFECTIVO",
              moneda = "COP",
              saldoInicialMinor = 0,
              diaCorte = null,
              color = "EMERALD",
              archivada = 0,
              createdAt = "2026-01-02T00:00:00Z",
              updatedAt = seed,
              deletedAt = null,
          ),
      )

  private val transferencias =
      listOf(
          TransferenciaRow(
              id = "tra-b",
              cuentaOrigenId = "cue-a",
              cuentaDestinoId = "cue-b",
              montoOrigenMinor = 4_000_000,
              montoDestinoMinor = 1_000,
              fecha = "2026-03-01",
              descripcion = "pago",
              createdAt = "2026-03-01T09:00:00Z",
              updatedAt = live,
              deletedAt = deleted,
          ),
          TransferenciaRow(
              id = "tra-a",
              cuentaOrigenId = "cue-b",
              cuentaDestinoId = "cue-a",
              montoOrigenMinor = 1,
              montoDestinoMinor = 1,
              fecha = "2026-03-02",
              descripcion = null,
              createdAt = "2026-03-02T09:00:00Z",
              updatedAt = seed,
              deletedAt = null,
          ),
      )

  private val recurrencias =
      listOf(
          RecurrenciaRow(
              id = "rec-b",
              tipo = "GASTO",
              montoMinor = 99_000,
              titulo = "Netflix",
              descripcion = "plan",
              categoriaId = "cat-b",
              cuentaId = "cue-b",
              medioPago = "DEBITO",
              frecuencia = "MENSUAL",
              fechaAncla = "2026-01-31",
              proximaFecha = "2026-02-28",
              createdAt = "2026-01-31T00:00:00Z",
              updatedAt = live,
              deletedAt = deleted,
          ),
          RecurrenciaRow(
              id = "rec-a",
              tipo = "INGRESO",
              montoMinor = 1,
              titulo = null,
              descripcion = null,
              categoriaId = "cat-a",
              cuentaId = "cue-a",
              medioPago = "TRANSFERENCIA",
              frecuencia = "SEMANAL",
              fechaAncla = "2026-01-01",
              proximaFecha = "2026-01-08",
              createdAt = "2026-01-01T00:00:00Z",
              updatedAt = seed,
              deletedAt = null,
          ),
      )

  private val presupuestos =
      listOf(
          PresupuestoRow("pre-b", "cat-b", "USD", 50_000, "2026-01-01T00:00:00Z", live, deleted),
          PresupuestoRow("pre-a", "cat-a", "COP", 1, "2026-01-02T00:00:00Z", seed, null),
      )

  private val correcciones =
      listOf(
          CorreccionFraseRow(
              id = "cor-b",
              origen = "voz",
              palabras = "mil quinientos",
              campo = "monto",
              leido = "1000",
              propuesto = "1500",
              guardado = "1500",
              createdAt = "2026-01-01T00:00:00Z",
              updatedAt = live,
              deletedAt = deleted,
          ),
          CorreccionFraseRow(
              id = "cor-a",
              origen = "texto",
              palabras = "taxi",
              campo = "categoria",
              leido = null,
              propuesto = null,
              guardado = null,
              createdAt = "2026-01-02T00:00:00Z",
              updatedAt = seed,
              deletedAt = null,
          ),
      )

  /** The table has a single row, so the two samples are alternatives, never stored together. */
  private val preferences =
      listOf(
          DatasetPreferenceRow(id = 1, monedaPrincipal = "USD", updatedAt = live),
          DatasetPreferenceRow(id = 1, monedaPrincipal = "COP", updatedAt = seed),
      )

  private val movimientoEtiquetas =
      listOf(
          MovimientoEtiquetaRow("mov-b", "tag-b", 1),
          MovimientoEtiquetaRow("mov-b", "tag-a", 0),
          MovimientoEtiquetaRow("mov-a", "tag-b", 0),
      )

  private val recurrenciaEtiquetas =
      listOf(
          RecurrenciaEtiquetaRow("rec-b", "tag-b", 0),
          RecurrenciaEtiquetaRow("rec-b", "tag-a", 1),
      )

  /** Sample root rows by table name. */
  val roots: Map<String, List<SyncRow>> =
      mapOf(
          SyncTables.Movimiento.name to movimientos,
          SyncTables.Categoria.name to categorias,
          SyncTables.Etiqueta.name to etiquetas,
          SyncTables.Cuenta.name to cuentas,
          SyncTables.Transferencia.name to transferencias,
          SyncTables.Recurrencia.name to recurrencias,
          SyncTables.Presupuesto.name to presupuestos,
          SyncTables.CorreccionFrase.name to correcciones,
          SyncTables.DatasetPreference.name to preferences,
      )

  /** Sample child rows by table name. */
  val children: Map<String, List<SyncRow>> =
      mapOf(
          SyncTables.MovimientoEtiqueta.name to movimientoEtiquetas,
          SyncTables.RecurrenciaEtiqueta.name to recurrenciaEtiquetas,
      )
}
