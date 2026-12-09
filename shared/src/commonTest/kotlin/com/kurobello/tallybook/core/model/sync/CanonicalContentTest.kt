package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class CanonicalContentTest {

  private val live = ChangeStamp.of(1_767_261_600_000, 1, "0123456789abcdef").value
  private val later = ChangeStamp.of(1_767_261_700_000, 2, "0123456789abcdef").value
  private val seed = ChangeStamp.SEED.value

  private fun hash(vararg aggregates: SyncAggregate) =
      CanonicalContent.hash(aggregates.asSequence())

  private fun SyncRoot.alone(vararg children: SyncChild) =
      hash(SyncAggregate.of(this, children.toList()))

  private fun movimiento(id: String = "mov") =
      MovimientoRow(
          id = id,
          tipo = "GASTO",
          montoMinor = 1_250_099,
          fecha = "2026-01-15",
          descripcion = "con Ana",
          createdAt = "2026-01-15T10:00:00.5Z",
          titulo = "almuerzo",
          categoriaId = "cat",
          cuentaId = "cue",
          medioPago = "CREDITO",
          recurrenciaId = "rec",
          updatedAt = live,
          deletedAt = null,
      )

  private fun categoria(
      nombre: String = "Comida",
      origen: String = "usuario",
      stamp: String = live,
  ) =
      CategoriaRow(
          id = "cat",
          nombre = nombre,
          padreId = null,
          icono = "food",
          color = "red",
          descripcion = null,
          origen = origen,
          oculta = 0,
          updatedAt = stamp,
          deletedAt = null,
      )

  private fun etiqueta(descripcion: String? = null) =
      EtiquetaRow("tag", "Viaje", descripcion, "2026-01-01T00:00:00Z", live, null)

  private fun cuenta(stamp: String = live) =
      CuentaRow(
          id = "cue",
          nombre = "Efectivo",
          tipo = "EFECTIVO",
          moneda = "COP",
          saldoInicialMinor = 5_000,
          diaCorte = 15,
          color = "green",
          archivada = 0,
          createdAt = "2026-01-01T00:00:00Z",
          updatedAt = stamp,
          deletedAt = null,
      )

  private fun transferencia() =
      TransferenciaRow(
          id = "tra",
          cuentaOrigenId = "cue",
          cuentaDestinoId = "cue2",
          montoOrigenMinor = 100,
          montoDestinoMinor = 90,
          fecha = "2026-01-15",
          descripcion = "pago",
          createdAt = "2026-01-15T10:00:00Z",
          updatedAt = live,
          deletedAt = null,
      )

  private fun recurrencia() =
      RecurrenciaRow(
          id = "rec",
          tipo = "GASTO",
          montoMinor = 100,
          titulo = "renta",
          descripcion = null,
          categoriaId = "cat",
          cuentaId = "cue",
          medioPago = "EFECTIVO",
          frecuencia = "MENSUAL",
          fechaAncla = "2026-01-01",
          proximaFecha = "2026-02-01",
          createdAt = "2026-01-01T00:00:00Z",
          updatedAt = live,
          deletedAt = null,
      )

  private fun presupuesto() =
      PresupuestoRow("pre", "cat", "COP", 1_000, "2026-01-01T00:00:00Z", live, null)

  private fun correccion() =
      CorreccionFraseRow(
          id = "cor",
          origen = "voz",
          palabras = "gaste diez",
          campo = "monto",
          leido = "10",
          propuesto = "10.000",
          guardado = "10000",
          createdAt = "2026-01-01T00:00:00Z",
          updatedAt = live,
          deletedAt = null,
      )

  private fun preference(stamp: String = live) = DatasetPreferenceRow(1, "COP", stamp)

  @Test
  fun emptyInputHashesTheHeaderOnly() {
    assertEquals(
        "bd76fbccc535fe1ca8ea0cd646780e605793810dbed94a0a3a0870bb4dfcc156",
        CanonicalContent.hash(emptySequence()),
    )
  }

  @Test
  fun lineEncodingIsPinned() {
    val aggregate =
        SyncAggregate.of(
            movimiento(),
            listOf(
                MovimientoEtiquetaRow("mov", "tag-b", 1),
                MovimientoEtiquetaRow("mov", "tag-a", 0),
            ),
        )

    assertEquals(
        """{"table":"movimiento","root":{"id":"mov","tipo":"GASTO","monto_minor":1250099,""" +
            """"fecha":"2026-01-15","descripcion":"con Ana","created_at":"2026-01-15T10:00:00.5Z",""" +
            """"titulo":"almuerzo","categoria_id":"cat","cuenta_id":"cue","medio_pago":"CREDITO",""" +
            """"recurrencia_id":"rec","updated_at":"$live","deleted_at":null},"children":[""" +
            """{"table":"movimiento_etiqueta","row":""" +
            """{"movimiento_id":"mov","etiqueta_id":"tag-a","posicion":0}},""" +
            """{"table":"movimiento_etiqueta","row":""" +
            """{"movimiento_id":"mov","etiqueta_id":"tag-b","posicion":1}}""" +
            "]}\n",
        CanonicalContent.line(aggregate),
    )
  }

  @Test
  fun stringsEscapeOnlyQuotesBackslashesAndControlCharacters() {
    val line = checkNotNull(CanonicalContent.line(SyncAggregate.of(etiqueta("a\"b\\c\n\u0001é/ñ"))))

    assertContains(line, "\"descripcion\":\"a\\\"b\\\\c\\u000a\\u0001é/ñ\"")
  }

  @Test
  fun goldenHashOfAFixedDataset() {
    val hash =
        hash(
            SyncAggregate.of(categoria()),
            SyncAggregate.of(preference()),
            SyncAggregate.of(
                movimiento(),
                listOf(
                    MovimientoEtiquetaRow("mov", "tag-a", 0),
                    MovimientoEtiquetaRow("mov", "tag-b", 1),
                ),
            ),
        )

    assertEquals("9cf2256db0751bb3e6a6c6cb494388915e23166e6daf2945e291808ede19b9ad", hash)
  }

  @Test
  fun equalContentHashesEqualAndDifferentKeysDiffer() {
    assertEquals(movimiento().alone(), movimiento().alone())
    assertNotEquals(movimiento("a").alone(), movimiento("b").alone())
  }

  @Test
  fun everyColumnOfEveryRootTableChangesTheHash() {
    val mov = movimiento()
    val cat = categoria()
    val tag = etiqueta()
    val cue = cuenta()
    val tra = transferencia()
    val rec = recurrencia()
    val pre = presupuesto()
    val cor = correccion()
    val pref = preference()
    val variants: List<Pair<SyncRoot, List<SyncRoot>>> =
        listOf(
            mov to
                listOf(
                    mov.copy(id = "x"),
                    mov.copy(tipo = "INGRESO"),
                    mov.copy(montoMinor = 1),
                    mov.copy(fecha = "2026-01-16"),
                    mov.copy(descripcion = null),
                    mov.copy(createdAt = "2026-01-15T10:00:01Z"),
                    mov.copy(titulo = null),
                    mov.copy(categoriaId = "x"),
                    mov.copy(cuentaId = "x"),
                    mov.copy(medioPago = "EFECTIVO"),
                    mov.copy(recurrenciaId = null),
                    mov.copy(updatedAt = later),
                    mov.copy(deletedAt = later),
                ),
            cat to
                listOf(
                    cat.copy(id = "x"),
                    cat.copy(nombre = "Otra"),
                    cat.copy(padreId = "p"),
                    cat.copy(icono = "x"),
                    cat.copy(color = "x"),
                    cat.copy(descripcion = "d"),
                    cat.copy(origen = "sistema"),
                    cat.copy(oculta = 1),
                    cat.copy(updatedAt = later),
                    cat.copy(deletedAt = later),
                ),
            tag to
                listOf(
                    tag.copy(id = "x"),
                    tag.copy(nombre = "x"),
                    tag.copy(descripcion = "x"),
                    tag.copy(createdAt = "x"),
                    tag.copy(updatedAt = later),
                    tag.copy(deletedAt = later),
                ),
            cue to
                listOf(
                    cue.copy(id = "x"),
                    cue.copy(nombre = "x"),
                    cue.copy(tipo = "x"),
                    cue.copy(moneda = "USD"),
                    cue.copy(saldoInicialMinor = 1),
                    cue.copy(diaCorte = null),
                    cue.copy(color = "x"),
                    cue.copy(archivada = 1),
                    cue.copy(createdAt = "x"),
                    cue.copy(updatedAt = later),
                    cue.copy(deletedAt = later),
                ),
            tra to
                listOf(
                    tra.copy(id = "x"),
                    tra.copy(cuentaOrigenId = "x"),
                    tra.copy(cuentaDestinoId = "x"),
                    tra.copy(montoOrigenMinor = 1),
                    tra.copy(montoDestinoMinor = 1),
                    tra.copy(fecha = "x"),
                    tra.copy(descripcion = null),
                    tra.copy(createdAt = "x"),
                    tra.copy(updatedAt = later),
                    tra.copy(deletedAt = later),
                ),
            rec to
                listOf(
                    rec.copy(id = "x"),
                    rec.copy(tipo = "INGRESO"),
                    rec.copy(montoMinor = 1),
                    rec.copy(titulo = null),
                    rec.copy(descripcion = "x"),
                    rec.copy(categoriaId = "x"),
                    rec.copy(cuentaId = "x"),
                    rec.copy(medioPago = "x"),
                    rec.copy(frecuencia = "x"),
                    rec.copy(fechaAncla = "x"),
                    rec.copy(proximaFecha = "x"),
                    rec.copy(createdAt = "x"),
                    rec.copy(updatedAt = later),
                    rec.copy(deletedAt = later),
                ),
            pre to
                listOf(
                    pre.copy(id = "x"),
                    pre.copy(categoriaId = "x"),
                    pre.copy(moneda = "USD"),
                    pre.copy(montoMinor = 1),
                    pre.copy(createdAt = "x"),
                    pre.copy(updatedAt = later),
                    pre.copy(deletedAt = later),
                ),
            cor to
                listOf(
                    cor.copy(id = "x"),
                    cor.copy(origen = "x"),
                    cor.copy(palabras = "x"),
                    cor.copy(campo = "x"),
                    cor.copy(leido = null),
                    cor.copy(propuesto = null),
                    cor.copy(guardado = null),
                    cor.copy(createdAt = "x"),
                    cor.copy(updatedAt = later),
                    cor.copy(deletedAt = later),
                ),
            pref to
                listOf(
                    pref.copy(id = 2),
                    pref.copy(monedaPrincipal = "USD"),
                    pref.copy(updatedAt = later),
                ),
        )

    for ((base, changes) in variants) {
      val table = base.key.table
      val hashes = changes.map { it.alone() }
      assertEquals(changes.size, hashes.toSet().size, "variants of $table collide")
      assertFalse(base.alone() in hashes, "a variant of $table equals the base")
    }
  }

  @Test
  fun everyChildColumnChangesTheHash() {
    val movChild = MovimientoEtiquetaRow("mov", "tag", 0)
    val recChild = RecurrenciaEtiquetaRow("rec", "tag", 0)

    val movHashes =
        listOf(
            movimiento().alone(movChild),
            movimiento().alone(movChild.copy(etiquetaId = "other")),
            movimiento().alone(movChild.copy(posicion = 1)),
        )
    val recHashes =
        listOf(
            recurrencia().alone(recChild),
            recurrencia().alone(recChild.copy(etiquetaId = "other")),
            recurrencia().alone(recChild.copy(posicion = 1)),
        )

    assertEquals(3, movHashes.toSet().size)
    assertEquals(3, recHashes.toSet().size)
  }

  @Test
  fun addingOrRemovingAChildChangesTheHash() {
    val tagA = MovimientoEtiquetaRow("mov", "tag-a", 0)
    val tagB = MovimientoEtiquetaRow("mov", "tag-b", 1)

    val hashes =
        setOf(movimiento().alone(), movimiento().alone(tagA), movimiento().alone(tagA, tagB))

    assertEquals(3, hashes.size)
  }

  @Test
  fun aTombstoneIsContent() {
    val deleted = movimiento().copy(deletedAt = later, updatedAt = later)

    assertNotEquals(movimiento().alone(), deleted.alone())
    assertNotEquals(hash(), deleted.alone())
  }

  @Test
  fun nullAndEmptyStringDiffer() {
    val hashes = setOf(etiqueta(null).alone(), etiqueta("").alone(), etiqueta("null").alone())

    assertEquals(3, hashes.size)
  }

  @Test
  fun aNumberAndAStringOfTheSameTextDiffer() {
    val asNumber = movimiento().copy(montoMinor = 7).alone()
    val asText = movimiento().copy(montoMinor = 7, descripcion = "7").alone()

    assertNotEquals(asNumber, asText)
  }

  @Test
  fun seedAggregatesContributeNothing() {
    val system = SyncAggregate.of(categoria(origen = "sistema", stamp = seed))
    val cuenta = SyncAggregate.of(cuenta(stamp = seed))
    val preference = SyncAggregate.of(preference(stamp = seed))
    val real = SyncAggregate.of(etiqueta())

    assertEquals(hash(), hash(system, cuenta, preference))
    assertEquals(hash(real), hash(system, cuenta, real))
  }

  @Test
  fun aSystemCategoriaIgnoresItsLocalizedName() {
    val spanish = categoria(nombre = "Comida", origen = "sistema")
    val english = categoria(nombre = "Food", origen = "sistema")

    assertEquals(spanish.alone(), english.alone())
    assertNotEquals(spanish.alone(), spanish.copy(color = "blue").alone())
    assertNotEquals(spanish.alone(), spanish.copy(origen = "usuario").alone())
  }

  @Test
  fun aCustomCategoriaNameCounts() {
    assertNotEquals(categoria(nombre = "Comida").alone(), categoria(nombre = "Food").alone())
  }

  @Test
  fun outOfOrderInputFailsFast() {
    val first = SyncAggregate.of(cuenta())
    val second = SyncAggregate.of(movimiento())

    hash(first, second)
    assertFailsWith<IllegalArgumentException> { hash(second, first) }
  }

  @Test
  fun duplicateKeysFail() {
    val aggregate = SyncAggregate.of(etiqueta())

    assertFailsWith<IllegalArgumentException> { hash(aggregate, aggregate) }
  }

  @Test
  fun orderIsCheckedAcrossSeedAggregatesToo() {
    val seeded = SyncAggregate.of(cuenta(stamp = seed))
    val before = SyncAggregate.of(categoria())
    val after = SyncAggregate.of(movimiento())

    hash(before, seeded, after)
    assertFailsWith<IllegalArgumentException> { hash(after, seeded, before) }
  }
}
