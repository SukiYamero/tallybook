package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.CampoCorreccion
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.Frecuencia
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.OrigenFrase
import com.kurobello.tallybook.core.model.TipoCuenta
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
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * A base envelope shaped like a real user's data, generated from a fixed seed so every run encodes
 * the same bytes. Ids are random UUIDs, the least compressible part of a row, and text comes from
 * small word pools, which makes the result a realistic rather than a best-case size.
 */
internal class SyncSizeDataset(private val movimientos: Int, seed: Long = SEED) {
  private val random = Random(seed + movimientos)
  private val aggregates = ArrayList<SyncAggregate>(movimientos + REFERENCE_ROWS)

  fun envelope(): SyncEnvelope {
    val cuentas = cuentas()
    val categorias = categorias()
    val etiquetas = etiquetas()
    val recurrencias = recurrencias(cuentas, categorias, etiquetas)
    presupuestos(categorias)
    correcciones()
    aggregates += SyncAggregate.of(DatasetPreferenceRow(1, "COP", stamp(START_MILLIS, 0)))
    movimientos(cuentas, categorias, etiquetas, recurrencias)
    val sorted = aggregates.sortedBy { it.key }
    return SyncEnvelope(
        schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
        datasetId = DATASET,
        ownerSubject = OWNER_SUBJECT,
        node = NODES.first(),
        createdAt = Instant.fromEpochMilliseconds(END_MILLIS),
        aggregates = sorted,
        base =
            SyncBaseInfo(
                manifest = List(MANIFEST_FILES) { driveId() },
                supersedes = emptyList(),
                contentHash = CanonicalContent.hash(sorted.asSequence()),
            ),
    )
  }

  private fun cuentas(): List<CuentaRow> =
      CUENTAS.mapIndexed { index, (nombre, tipo, moneda) ->
            CuentaRow(
                id = uuid(),
                nombre = nombre,
                tipo = tipo.name,
                moneda = moneda,
                saldoInicialMinor = random.nextLong(0, 5_000_000_00),
                diaCorte = if (tipo == TipoCuenta.CREDITO) random.nextLong(1, 29) else null,
                color = TINTS[index % TINTS.size].storageKey,
                archivada = if (index == CUENTAS.lastIndex) 1 else 0,
                createdAt = instant(START_MILLIS),
                updatedAt = stamp(START_MILLIS, index),
                deletedAt = null,
            )
          }
          .onEach { aggregates += SyncAggregate.of(it) }

  private fun categorias(): List<CategoriaRow> {
    val roots =
        List(CATEGORIAS_ROOTS) { index ->
          category(NOMBRES_CATEGORIA[index], padreId = null, index = index, system = index < 8)
        }
    val children =
        List(CATEGORIAS_CHILDREN) { index ->
          category(
              nombre = "${NOMBRES_CATEGORIA[index % NOMBRES_CATEGORIA.size]} ${index + 1}",
              padreId = roots[index % roots.size].id,
              index = index + CATEGORIAS_ROOTS,
              system = false,
          )
        }
    return (roots + children).onEach { aggregates += SyncAggregate.of(it) }
  }

  private fun category(nombre: String, padreId: String?, index: Int, system: Boolean) =
      CategoriaRow(
          id = if (system) "cat_${nombre.lowercase()}" else uuid(),
          nombre = nombre,
          padreId = padreId,
          icono = ICONS[index % ICONS.size].storageKey,
          color = TINTS[index % TINTS.size].storageKey,
          descripcion = if (random.nextInt(4) == 0) phrase(3) else null,
          origen = (if (system) CategoriaOrigen.SISTEMA else CategoriaOrigen.USUARIO).storageKey,
          oculta = 0,
          updatedAt = stamp(START_MILLIS + index * MINUTE, 0),
          deletedAt = null,
      )

  private fun etiquetas(): List<EtiquetaRow> =
      List(ETIQUETAS) { index ->
            val millis = START_MILLIS + random.nextLong(0, SPAN_MILLIS)
            EtiquetaRow(
                id = uuid(),
                nombre = WORDS[index % WORDS.size].replaceFirstChar { it.uppercase() },
                descripcion = if (index % 5 == 0) phrase(4) else null,
                createdAt = instant(millis),
                updatedAt = stamp(millis, 0),
                deletedAt = null,
            )
          }
          .onEach { aggregates += SyncAggregate.of(it) }

  private fun recurrencias(
      cuentas: List<CuentaRow>,
      categorias: List<CategoriaRow>,
      etiquetas: List<EtiquetaRow>,
  ): List<RecurrenciaRow> =
      List(RECURRENCIAS) {
        val millis = START_MILLIS + random.nextLong(0, SPAN_MILLIS)
        val root =
            RecurrenciaRow(
                id = uuid(),
                tipo = if (random.nextInt(10) == 0) "INGRESO" else "GASTO",
                montoMinor = amount(),
                titulo = MERCHANTS.random(random),
                descripcion = if (random.nextBoolean()) phrase(4) else null,
                categoriaId = categorias.random(random).id,
                cuentaId = cuentas.random(random).id,
                medioPago = MedioPago.entries.random(random).name,
                frecuencia = Frecuencia.entries.random(random).name,
                fechaAncla = date(millis),
                proximaFecha = date(millis + 30 * DAY),
                createdAt = instant(millis),
                updatedAt = stamp(millis, 0),
                deletedAt = null,
            )
        val tags =
            etiquetas.shuffled(random).take(random.nextInt(3)).mapIndexed { position, tag ->
              RecurrenciaEtiquetaRow(root.id, tag.id, position.toLong())
            }
        aggregates += SyncAggregate.of(root, tags)
        root
      }

  private fun presupuestos(categorias: List<CategoriaRow>) {
    categorias.take(PRESUPUESTOS).forEach { categoria ->
      val millis = START_MILLIS + random.nextLong(0, SPAN_MILLIS)
      aggregates +=
          SyncAggregate.of(
              PresupuestoRow(
                  id = uuid(),
                  categoriaId = categoria.id,
                  moneda = "COP",
                  montoMinor = amount(),
                  createdAt = instant(millis),
                  updatedAt = stamp(millis, 0),
                  deletedAt = null,
              )
          )
    }
  }

  private fun correcciones() {
    repeat(CORRECCIONES) {
      val millis = START_MILLIS + random.nextLong(0, SPAN_MILLIS)
      aggregates +=
          SyncAggregate.of(
              CorreccionFraseRow(
                  id = uuid(),
                  origen = OrigenFrase.entries.random(random).name,
                  palabras = phrase(6),
                  campo = CampoCorreccion.entries.random(random).name,
                  leido = MERCHANTS.random(random),
                  propuesto = MERCHANTS.random(random),
                  guardado = MERCHANTS.random(random),
                  createdAt = instant(millis),
                  updatedAt = stamp(millis, 0),
                  deletedAt = null,
              )
          )
    }
  }

  private fun movimientos(
      cuentas: List<CuentaRow>,
      categorias: List<CategoriaRow>,
      etiquetas: List<EtiquetaRow>,
      recurrencias: List<RecurrenciaRow>,
  ) {
    repeat(movimientos) {
      val createdMillis = START_MILLIS + random.nextLong(0, SPAN_MILLIS)
      val edited = random.nextInt(4) == 0
      val updatedMillis =
          if (edited) createdMillis + random.nextLong(MINUTE, 30 * DAY) else createdMillis
      val tombstone = random.nextInt(100) < TOMBSTONE_PERCENT
      val lastStamp =
          stamp(if (tombstone) updatedMillis + random.nextLong(MINUTE, DAY) else updatedMillis)
      val gasto = random.nextInt(10) != 0
      val medio = MedioPago.entries.random(random)
      val root =
          MovimientoRow(
              id = uuid(),
              tipo = if (gasto) "GASTO" else "INGRESO",
              montoMinor = amount(),
              fecha = date(createdMillis),
              descripcion =
                  if (random.nextInt(100) < DESCRIPTION_PERCENT) phrase(random.nextInt(2, 7))
                  else null,
              createdAt = instant(createdMillis),
              titulo = if (random.nextInt(100) < TITLE_PERCENT) title() else null,
              categoriaId = categorias.random(random).id,
              cuentaId = cuentas.random(random).id,
              medioPago = if (!gasto && medio == MedioPago.DEBITO) "TRANSFERENCIA" else medio.name,
              recurrenciaId =
                  if (random.nextInt(100) < RECURRING_PERCENT) recurrencias.random(random).id
                  else null,
              updatedAt = lastStamp,
              deletedAt = if (tombstone) lastStamp else null,
          )
      val tags =
          etiquetas.shuffled(random).take(tagCount()).mapIndexed { position, tag ->
            MovimientoEtiquetaRow(root.id, tag.id, position.toLong())
          }
      aggregates += SyncAggregate.of(root, tags)
    }
  }

  private fun tagCount(): Int =
      when (random.nextInt(100)) {
        in 0 until 40 -> 0
        in 40 until 75 -> 1
        in 75 until 93 -> 2
        else -> 3
      }

  // Log-uniform from 1,000 to about 3,000,000 whole units, as real spending is, in minor units.
  private fun amount(): Long {
    val units = 10.0.pow(3.0 + random.nextDouble() * 3.5).toLong()
    return units / 50 * 50 * 100
  }

  private fun title(): String {
    val merchant = MERCHANTS.random(random)
    return if (random.nextInt(5) == 0) "$merchant #${random.nextInt(1, 999)}" else merchant
  }

  private fun phrase(words: Int): String = List(words) { WORDS.random(random) }.joinToString(" ")

  private fun uuid(): String = Uuid.fromLongs(random.nextLong(), random.nextLong()).toString()

  private fun driveId(): String =
      List(DRIVE_ID_LENGTH) { ID_ALPHABET.random(random) }.joinToString("")

  private fun stamp(millis: Long, counter: Int = random.nextInt(0, 12)): String =
      ChangeStamp.of(millis, counter, NODES.random(random)).value

  private fun instant(millis: Long): String = Instant.fromEpochMilliseconds(millis).toString()

  private fun date(millis: Long): String =
      Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.UTC).date.toString()

  private companion object {
    const val SEED = 20_260_101L
    const val MINUTE = 60_000L
    const val DAY = 24 * 60 * MINUTE
    const val START_MILLIS = 1_640_995_200_000L
    const val SPAN_MILLIS = 4 * 365 * DAY
    const val END_MILLIS = START_MILLIS + SPAN_MILLIS
    const val TOMBSTONE_PERCENT = 5
    const val DESCRIPTION_PERCENT = 45
    const val TITLE_PERCENT = 85
    const val RECURRING_PERCENT = 5
    const val CATEGORIAS_ROOTS = 14
    const val CATEGORIAS_CHILDREN = 26
    const val ETIQUETAS = 25
    const val RECURRENCIAS = 24
    const val PRESUPUESTOS = 12
    const val CORRECCIONES = 60
    const val MANIFEST_FILES = 50
    const val DRIVE_ID_LENGTH = 33
    const val REFERENCE_ROWS = 200
    const val ID_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-"
    const val OWNER_SUBJECT = "109876543210987654321"

    val DATASET: DatasetId = DatasetId.parse("size-dataset") ?: error("dataset id")
    val NODES = listOf("a1b2c3d4e5f60718", "0f1e2d3c4b5a6978", "9988776655443322")
    val ICONS = CategoryIcon.entries
    val TINTS = CategoryTint.entries

    val CUENTAS =
        listOf(
            Triple("Efectivo", TipoCuenta.EFECTIVO, "COP"),
            Triple("Bancolombia", TipoCuenta.BANCO, "COP"),
            Triple("Nequi", TipoCuenta.BANCO, "COP"),
            Triple("Visa Platinum", TipoCuenta.CREDITO, "COP"),
            Triple("Wise USD", TipoCuenta.BANCO, "USD"),
            Triple("Cuenta antigua", TipoCuenta.BANCO, "COP"),
        )

    val NOMBRES_CATEGORIA =
        listOf(
            "Comida",
            "Transporte",
            "Hogar",
            "Salud",
            "Ocio",
            "Educación",
            "Ropa",
            "Mascotas",
            "Regalos",
            "Viajes",
            "Servicios",
            "Trabajo",
            "Impuestos",
            "Otros",
            "Mercado",
            "Restaurantes",
            "Café",
            "Gasolina",
            "Taxi",
            "Arriendo",
            "Gimnasio",
            "Streaming",
        )

    val MERCHANTS =
        listOf(
            "Éxito",
            "Jumbo",
            "Rappi",
            "Uber",
            "DiDi",
            "Netflix",
            "Spotify",
            "Claro",
            "Tigo",
            "Farmatodo",
            "Droguería La Rebaja",
            "Starbucks",
            "Juan Valdez",
            "Crepes & Waffles",
            "Frisby",
            "El Corral",
            "Homecenter",
            "Falabella",
            "Terpel",
            "Biomax",
            "Metro",
            "Cine Colombia",
            "Amazon",
            "MercadoLibre",
            "Alkosto",
            "Ara",
            "D1",
            "Olímpica",
            "Almuerzo",
            "Cena",
            "Desayuno",
            "Tinto",
            "Parqueadero",
            "Peaje",
            "Gasolina",
            "Arriendo",
            "Administración",
            "Agua",
            "Luz",
            "Gas",
            "Internet",
            "Celular",
            "Seguro",
            "Médico",
            "Dentista",
            "Peluquería",
            "Lavandería",
            "Regalo cumpleaños",
            "Mercado semanal",
        )

    val WORDS =
        listOf(
            "con",
            "para",
            "de",
            "la",
            "el",
            "compra",
            "pago",
            "cuota",
            "mes",
            "semana",
            "Ana",
            "Pedro",
            "Luis",
            "María",
            "casa",
            "carro",
            "moto",
            "viaje",
            "cena",
            "almuerzo",
            "familia",
            "amigos",
            "trabajo",
            "oficina",
            "domicilio",
            "factura",
            "servicio",
            "suscripción",
            "regalo",
            "cumpleaños",
            "ropa",
            "zapatos",
            "mercado",
            "frutas",
            "verduras",
            "carne",
            "pollo",
            "pan",
            "leche",
            "café",
            "cerveza",
            "vino",
            "cine",
            "concierto",
            "taxi",
            "bus",
            "gasolina",
            "peaje",
            "parqueadero",
            "lavado",
            "médico",
            "medicinas",
            "gimnasio",
            "curso",
            "libro",
            "papelería",
            "internet",
            "celular",
            "arriendo",
            "luz",
            "agua",
            "gas",
            "seguro",
            "impuesto",
            "reembolso",
            "préstamo",
            "ahorro",
            "inversión",
            "bono",
            "prima",
            "salario",
            "freelance",
            "venta",
            "devolución",
            "propina",
            "descuento",
            "promoción",
            "envío",
            "repuesto",
            "reparación",
            "mantenimiento",
            "limpieza",
            "aseo",
            "mascota",
            "veterinario",
            "juguete",
            "colegio",
            "universidad",
            "matrícula",
            "uniforme",
            "transporte",
            "tiquete",
            "hotel",
            "hospedaje",
            "comida",
            "snack",
            "postre",
            "helado",
            "pizza",
            "hamburguesa",
            "sushi",
            "arepa",
            "empanada",
        )
  }
}
