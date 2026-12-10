package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CanonicalContent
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
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlin.time.Instant
import okio.Buffer
import okio.buffer

internal const val OWNER = "owner-subject-1"
internal const val NODE = "0123456789abcdef"
internal val DATASET: DatasetId = DatasetId.parse("dataset-1") ?: error("fixture dataset id")

internal fun stamp(millis: Long, counter: Int = 0): String =
    ChangeStamp.of(1_767_261_600_000 + millis, counter, NODE).value

private const val CREATED = "2026-01-01T10:00:00.5Z"
private val LIVE = stamp(1)
private val LATER = stamp(2, counter = 3)

internal val expectation = SyncExpectation(OWNER, DATASET, sha256 = null)

internal fun movimiento(
    id: String,
    categoriaId: String = "cat-user",
    cuentaId: String = "cue-cop",
    montoMinor: Long = 1_250_099,
    descripcion: String? = "con Ana",
    updatedAt: String = LIVE,
    deletedAt: String? = null,
    tipo: String = "GASTO",
    medioPago: String = "CREDITO",
    fecha: String = "2026-01-15",
) =
    MovimientoRow(
        id = id,
        tipo = tipo,
        montoMinor = montoMinor,
        fecha = fecha,
        descripcion = descripcion,
        createdAt = CREATED,
        titulo = "almuerzo \"del día\" \\ \u0001 ñ 🍽",
        categoriaId = categoriaId,
        cuentaId = cuentaId,
        medioPago = medioPago,
        recurrenciaId = null,
        updatedAt = updatedAt,
        deletedAt = deletedAt,
    )

internal fun categoria(
    id: String,
    nombre: String = "Comida",
    origen: String = "usuario",
    icono: String = CategoryIcon.UTENSILS.storageKey,
    color: String = CategoryTint.EMERALD.storageKey,
    oculta: Long = 0,
    padreId: String? = null,
    updatedAt: String = LIVE,
    deletedAt: String? = null,
) =
    CategoriaRow(
        id = id,
        nombre = nombre,
        padreId = padreId,
        icono = icono,
        color = color,
        descripcion = null,
        origen = origen,
        oculta = oculta,
        updatedAt = updatedAt,
        deletedAt = deletedAt,
    )

internal fun cuenta(
    id: String,
    tipo: String = "BANCO",
    moneda: String = "COP",
    diaCorte: Long? = null,
    archivada: Long = 0,
) =
    CuentaRow(
        id = id,
        nombre = "Cuenta $id",
        tipo = tipo,
        moneda = moneda,
        saldoInicialMinor = 5_000,
        diaCorte = diaCorte,
        color = CategoryTint.BLUE.storageKey,
        archivada = archivada,
        createdAt = CREATED,
        updatedAt = LIVE,
        deletedAt = null,
    )

internal fun transferencia(
    montoOrigen: Long = 10_000,
    montoDestino: Long = 2_500,
    destino: String = "cue-usd",
) =
    TransferenciaRow(
        id = "tra-1",
        cuentaOrigenId = "cue-cop",
        cuentaDestinoId = destino,
        montoOrigenMinor = montoOrigen,
        montoDestinoMinor = montoDestino,
        fecha = "2026-02-01",
        descripcion = null,
        createdAt = CREATED,
        updatedAt = LIVE,
        deletedAt = null,
    )

internal fun recurrencia(frecuencia: String = "MENSUAL") =
    RecurrenciaRow(
        id = "rec-1",
        tipo = "GASTO",
        montoMinor = 90_000,
        titulo = "Arriendo",
        descripcion = null,
        categoriaId = "cat-user",
        cuentaId = "cue-cop",
        medioPago = "TRANSFERENCIA",
        frecuencia = frecuencia,
        fechaAncla = "2026-01-05",
        proximaFecha = "2026-02-05",
        createdAt = CREATED,
        updatedAt = LIVE,
        deletedAt = null,
    )

internal fun correccion(campo: String = "MONTO") =
    CorreccionFraseRow(
        id = "cor-1",
        origen = "DICTADO",
        palabras = "[\"gasté\",\"veinte\"]",
        campo = campo,
        leido = "20",
        propuesto = "20.00",
        guardado = null,
        createdAt = CREATED,
        updatedAt = LIVE,
        deletedAt = null,
    )

/** Tombstones, a revived row, edge amounts, tags, and a row of every synced table. */
internal fun fixtureAggregates(): List<SyncAggregate> =
    listOf(
            SyncAggregate.of(categoria("cat_otros", nombre = "Otros", origen = "sistema")),
            SyncAggregate.of(
                categoria("cat-user", nombre = "Café ☕", oculta = 1, updatedAt = LATER)
            ),
            SyncAggregate.of(categoria("cat-gone", deletedAt = LATER, updatedAt = LATER)),
            SyncAggregate.of(categoria("cat-child", padreId = "cat-user")),
            SyncAggregate.of(correccion()),
            SyncAggregate.of(cuenta("cue-cop", diaCorte = 15)),
            SyncAggregate.of(cuenta("cue-clp", tipo = "EFECTIVO", moneda = "CLP", archivada = 1)),
            SyncAggregate.of(cuenta("cue-usd", tipo = "CREDITO", moneda = "USD")),
            SyncAggregate.of(DatasetPreferenceRow(1, "COP", LIVE)),
            SyncAggregate.of(EtiquetaRow("tag-a", "Viaje", "para el verano", CREATED, LIVE, null)),
            SyncAggregate.of(EtiquetaRow("tag-b", "Viejo", null, CREATED, LATER, LATER)),
            SyncAggregate.of(
                movimiento("mov-1", montoMinor = Money.MAX_MINOR_UNITS),
                listOf(
                    MovimientoEtiquetaRow("mov-1", "tag-b", 1),
                    MovimientoEtiquetaRow("mov-1", "tag-a", 0),
                ),
            ),
            SyncAggregate.of(
                movimiento("mov-2", categoriaId = CATEGORIA_OTROS_ID, descripcion = null)
            ),
            SyncAggregate.of(movimiento("mov-3", deletedAt = LATER, updatedAt = LATER)),
            SyncAggregate.of(movimiento("mov-4", cuentaId = "cue-clp", montoMinor = 1_500)),
            SyncAggregate.of(
                PresupuestoRow("pre-1", "cat-user", "COP", 800_000, CREATED, LIVE, null)
            ),
            SyncAggregate.of(
                recurrencia(),
                listOf(RecurrenciaEtiquetaRow("rec-1", "tag-a", 0)),
            ),
            SyncAggregate.of(transferencia()),
        )
        .sortedBy { it.key }

internal fun changeEnvelope(
    aggregates: List<SyncAggregate> = fixtureAggregates(),
    schemaVersion: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
) =
    SyncEnvelope(
        schemaVersion = schemaVersion,
        datasetId = DATASET,
        ownerSubject = OWNER,
        node = NODE,
        createdAt = Instant.parse("2026-03-01T12:30:45.123456789Z"),
        aggregates = aggregates,
    )

internal fun baseEnvelope(
    aggregates: List<SyncAggregate> = fixtureAggregates(),
    contentHash: String = CanonicalContent.hash(aggregates.asSequence()),
) =
    changeEnvelope(aggregates)
        .copy(
            base =
                SyncBaseInfo(
                    manifest = listOf("file-a", "file-b"),
                    supersedes = listOf("base-old"),
                    contentHash = contentHash,
                )
        )

internal fun inflate(bytes: ByteArray): String =
    inflating(Buffer().write(bytes), maxInflated = 1L shl 30).buffer().readUtf8()

internal fun deflate(text: String): ByteArray {
  val out = Buffer()
  gzip(out).buffer().closing { it.writeUtf8(text) }
  return out.readByteArray()
}

/** Rewrites the decompressed text of [bytes] and compresses it again. */
internal fun ByteArray.edited(from: String, to: String, all: Boolean = false): ByteArray {
  val text = inflate(this)
  check(from in text) { "Fixture text '$from' not found" }
  return deflate(if (all) text.replace(from, to) else text.replaceFirst(from, to))
}
