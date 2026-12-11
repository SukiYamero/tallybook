package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SyncMergeTest {

  private val nodeA = "00000000000000a1"
  private val nodeB = "00000000000000b2"
  private val seedStamp = ChangeStamp.SEED.value

  private fun stamp(millis: Long, counter: Int = 0, node: String = nodeA) =
      ChangeStamp.of(BASE_MILLIS + millis, counter, node).value

  private fun movimiento(
      id: String = "mov",
      stamp: String,
      deleted: Boolean = false,
      montoMinor: Long = 1_000,
      categoriaId: String = "cat",
      cuentaId: String = "cue",
  ) =
      MovimientoRow(
          id = id,
          tipo = "GASTO",
          montoMinor = montoMinor,
          fecha = "2026-01-15",
          descripcion = null,
          createdAt = "2026-01-15T10:00:00Z",
          titulo = null,
          categoriaId = categoriaId,
          cuentaId = cuentaId,
          medioPago = "EFECTIVO",
          recurrenciaId = null,
          updatedAt = stamp,
          deletedAt = stamp.takeIf { deleted },
      )

  private fun movimientoTag(movimientoId: String, etiquetaId: String, posicion: Long = 0) =
      MovimientoEtiquetaRow(movimientoId, etiquetaId, posicion)

  private fun categoria(
      id: String = "cat",
      nombre: String = "Comida",
      origen: String = "usuario",
      oculta: Long = 0,
      stamp: String,
      deleted: Boolean = false,
  ) =
      CategoriaRow(
          id = id,
          nombre = nombre,
          padreId = null,
          icono = "food",
          color = "red",
          descripcion = null,
          origen = origen,
          oculta = oculta,
          updatedAt = stamp,
          deletedAt = stamp.takeIf { deleted },
      )

  private fun etiqueta(id: String = "tag", nombre: String = "Viaje", stamp: String) =
      EtiquetaRow(id, nombre, null, "2026-01-01T00:00:00Z", stamp, null)

  private fun cuenta(
      id: String = "cue",
      nombre: String = "Efectivo",
      stamp: String,
      deleted: Boolean = false,
  ) =
      CuentaRow(
          id = id,
          nombre = nombre,
          tipo = "EFECTIVO",
          moneda = "COP",
          saldoInicialMinor = 0,
          diaCorte = null,
          color = "green",
          archivada = 0,
          createdAt = "2026-01-01T00:00:00Z",
          updatedAt = stamp,
          deletedAt = stamp.takeIf { deleted },
      )

  private fun presupuesto(id: String, categoriaId: String = "cat", stamp: String) =
      PresupuestoRow(id, categoriaId, "COP", 500_000, "2026-01-01T00:00:00Z", stamp, null)

  private fun preference(moneda: String, stamp: String) =
      DatasetPreferenceRow(id = 1, monedaPrincipal = moneda, updatedAt = stamp)

  private fun aggregate(root: SyncRoot, vararg children: SyncChild) =
      SyncAggregate.of(root, children.toList())

  private fun localOf(vararg aggregates: SyncAggregate) = aggregates.associateBy { it.key }

  private fun Map<AggregateKey, SyncAggregate>.hash() =
      CanonicalContent.hash(values.sortedBy { it.key }.asSequence())

  private fun fold(vararg files: List<SyncAggregate>): Map<AggregateKey, SyncAggregate> =
      files.fold(emptyMap()) { acc, file -> SyncMerge.merge(acc, file.asSequence()).aggregates }

  private fun SyncAggregate.mergedInto(vararg local: SyncAggregate) =
      SyncMerge.merge(localOf(*local), sequenceOf(this))

  @Test
  fun editAfterDeletionRevivesTheRow() {
    val deleted = aggregate(movimiento(stamp = stamp(1), deleted = true))
    val edited = aggregate(movimiento(stamp = stamp(2), montoMinor = 2_000))

    val result = edited.mergedInto(deleted)

    assertEquals(edited, result.aggregates.getValue(edited.key))
    assertEquals(setOf(edited.key), result.changed)
  }

  @Test
  fun deletionAfterEditRemovesTheRow() {
    val edited = aggregate(movimiento(stamp = stamp(1), montoMinor = 2_000))
    val deleted = aggregate(movimiento(stamp = stamp(2), deleted = true))

    val result = deleted.mergedInto(edited)

    assertEquals(deleted, result.aggregates.getValue(edited.key))
    assertEquals(setOf(edited.key), result.changed)
  }

  @Test
  fun staleDeletionAndStaleEditLoseWhateverTheApplyOrder() {
    val deleted = aggregate(movimiento(stamp = stamp(1), deleted = true))
    val edited = aggregate(movimiento(stamp = stamp(2)))

    assertEquals(edited, SyncMerge.winner(deleted, edited))
    assertEquals(edited, SyncMerge.winner(edited, deleted))
  }

  @Test
  fun reviveAfterDeleteAfterEditEndsAtTheLatestStamp() {
    val edited = aggregate(movimiento(stamp = stamp(1), montoMinor = 2_000))
    val deleted = aggregate(movimiento(stamp = stamp(2), deleted = true))
    val revived = aggregate(movimiento(stamp = stamp(3), montoMinor = 2_000))

    val everyOrder =
        listOf(edited, deleted, revived).let { files ->
          listOf(
              files,
              listOf(files[2], files[1], files[0]),
              listOf(files[1], files[2], files[0]),
          )
        }

    for (order in everyOrder) {
      assertEquals(revived, SyncMerge.merge(emptyMap(), order.asSequence()).aggregates[revived.key])
    }
  }

  @Test
  fun childSetIsReplacedByTheWinnerNotUnioned() {
    val older =
        aggregate(
            movimiento(stamp = stamp(1)),
            movimientoTag("mov", "t1", 0),
            movimientoTag("mov", "t2", 1),
        )
    val newer = aggregate(movimiento(stamp = stamp(2)), movimientoTag("mov", "t3", 0))
    val cleared = aggregate(movimiento(stamp = stamp(3)))

    assertEquals(listOf("mov:t3"), newer.mergedInto(older).aggregates.childIds())
    assertEquals(listOf("mov:t3"), older.mergedInto(newer).aggregates.childIds())
    assertEquals(emptyList(), cleared.mergedInto(newer, older).aggregates.childIds())
  }

  private fun Map<AggregateKey, SyncAggregate>.childIds() =
      getValue(AggregateKey("movimiento", "mov")).children.map { it.key.id }

  @Test
  fun seedIsInsertedWhenAbsent() {
    val system = aggregate(categoria("sys", "Comida", origen = "sistema", stamp = seedStamp))

    val result = SyncMerge.merge(emptyMap(), sequenceOf(system))

    assertEquals(system, result.aggregates.getValue(system.key))
    assertEquals(setOf(system.key), result.changed)
  }

  @Test
  fun incomingSeedNeverReplacesALocalRow() {
    val local = aggregate(categoria("sys", "Mine", origen = "sistema", stamp = stamp(1)))
    val staleSeed = aggregate(categoria("sys", "Theirs", origen = "sistema", stamp = seedStamp))

    val result = staleSeed.mergedInto(local)

    assertEquals(local, result.aggregates.getValue(local.key))
    assertEquals(emptySet(), result.changed)
  }

  @Test
  fun incomingSeedKeepsALocalSeedWithDifferentContent() {
    val local = aggregate(movimiento(stamp = seedStamp, montoMinor = 1))
    val incoming = aggregate(movimiento(stamp = seedStamp, montoMinor = 2))

    assertEquals(local, SyncMerge.winner(local, incoming))
    assertEquals(incoming, SyncMerge.winner(incoming, local))
  }

  @Test
  fun realStampReplacesLocalSeed() {
    val local = aggregate(categoria("sys", "Comida", origen = "sistema", stamp = seedStamp))
    val hidden =
        aggregate(categoria("sys", "Comida", origen = "sistema", oculta = 1, stamp = stamp(1)))

    assertEquals(hidden, hidden.mergedInto(local).aggregates.getValue(hidden.key))
  }

  @Test
  fun systemCategoriaKeepsLocalNombreWhateverWins() {
    val local = aggregate(categoria("sys", "Comida", origen = "sistema", stamp = stamp(1)))
    val incoming =
        aggregate(categoria("sys", "Food", origen = "sistema", oculta = 1, stamp = stamp(2)))

    val result = incoming.mergedInto(local).aggregates.getValue(local.key)

    val root = result.root as CategoriaRow
    assertEquals("Comida", root.nombre)
    assertEquals(1L, root.oculta)
  }

  @Test
  fun systemCategoriaDifferingOnlyInNombreIsNotChanged() {
    val local = aggregate(categoria("sys", "Comida", origen = "sistema", stamp = stamp(1)))
    val incoming = aggregate(categoria("sys", "Food", origen = "sistema", stamp = stamp(2)))
    val relabelled = aggregate(categoria("sys", "Food", origen = "sistema", stamp = stamp(1)))

    assertEquals(local, relabelled.mergedInto(local).aggregates.getValue(local.key))
    assertEquals(emptySet(), relabelled.mergedInto(local).changed)
    assertEquals(setOf(local.key), incoming.mergedInto(local).changed)
  }

  @Test
  fun userCategoriaNombreFollowsTheWinner() {
    val local = aggregate(categoria(nombre = "Comida", stamp = stamp(1)))
    val incoming = aggregate(categoria(nombre = "Mercado", stamp = stamp(2)))

    val result = incoming.mergedInto(local).aggregates.getValue(local.key)

    assertEquals("Mercado", (result.root as CategoriaRow).nombre)
  }

  @Test
  fun sameNameOnTwoDevicesKeepsBothRows() {
    val local =
        listOf(
            aggregate(categoria("cat-a", "Viajes", stamp = stamp(1, node = nodeA))),
            aggregate(etiqueta("tag-a", "Viaje", stamp(1, node = nodeA))),
            aggregate(cuenta("cue-a", "Nequi", stamp(1, node = nodeA))),
        )
    val incoming =
        listOf(
            aggregate(categoria("cat-b", "Viajes", stamp = stamp(2, node = nodeB))),
            aggregate(etiqueta("tag-b", "Viaje", stamp(2, node = nodeB))),
            aggregate(cuenta("cue-b", "Nequi", stamp(2, node = nodeB))),
        )

    val result = SyncMerge.merge(local.associateBy { it.key }, incoming.asSequence())

    assertEquals((local + incoming).map { it.key }.toSet(), result.aggregates.keys)
    assertEquals(incoming.map { it.key }.toSet(), result.changed)
  }

  @Test
  fun presupuestoForTheSameCategoriaOnTwoDevicesKeepsBothRows() {
    val onA = aggregate(presupuesto("pre-a", stamp = stamp(1, node = nodeA)))
    val onB = aggregate(presupuesto("pre-b", stamp = stamp(2, node = nodeB)))

    val result = onB.mergedInto(onA)

    assertEquals(setOf(onA.key, onB.key), result.aggregates.keys)
  }

  @Test
  fun liveRowsReferencingTombstonedRowsAreKeptAsIs() {
    val deletedCuenta = aggregate(cuenta(stamp = stamp(5, node = nodeB), deleted = true))
    val deletedCategoria = aggregate(categoria(stamp = stamp(5, node = nodeB), deleted = true))
    val liveMovimiento = aggregate(movimiento(stamp = stamp(1, node = nodeA)))
    val liveCuenta = aggregate(cuenta(stamp = stamp(1, node = nodeA)))
    val liveCategoria = aggregate(categoria(stamp = stamp(1, node = nodeA)))

    val result =
        SyncMerge.merge(
            localOf(liveMovimiento, liveCuenta, liveCategoria),
            sequenceOf(deletedCuenta, deletedCategoria),
        )

    assertEquals(liveMovimiento, result.aggregates.getValue(liveMovimiento.key))
    assertEquals(deletedCuenta, result.aggregates.getValue(deletedCuenta.key))
    assertEquals(deletedCategoria, result.aggregates.getValue(deletedCategoria.key))
    assertEquals(setOf(deletedCuenta.key, deletedCategoria.key), result.changed)
  }

  @Test
  fun deviceAheadOfRealTimeWinsAConcurrentEdit() {
    val ahead = aggregate(movimiento(stamp = stamp(60_000, node = nodeB), montoMinor = 1))
    val behind = aggregate(movimiento(stamp = stamp(1_000, node = nodeA), montoMinor = 2))

    assertEquals(ahead, SyncMerge.winner(behind, ahead))
    assertEquals(ahead, SyncMerge.winner(ahead, behind))
  }

  @Test
  fun stampOrderIsMillisThenCounterThenNode() {
    val millis = aggregate(movimiento(stamp = stamp(2, counter = 0, node = nodeA)))
    val counter = aggregate(movimiento(stamp = stamp(1, counter = 9, node = nodeB)))
    val node = aggregate(movimiento(stamp = stamp(1, counter = 9, node = nodeA)))

    assertEquals(millis, SyncMerge.winner(counter, millis))
    assertEquals(counter, SyncMerge.winner(node, counter))
  }

  @Test
  fun datasetPreferenceIsASingleRowDecidedByStamp() {
    val onA = aggregate(preference("COP", stamp(1, node = nodeA)))
    val onB = aggregate(preference("USD", stamp(2, node = nodeB)))

    val result = onA.mergedInto(onB)

    assertEquals(1, result.aggregates.size)
    assertEquals(onB, result.aggregates.getValue(onB.key))
    assertEquals(emptySet(), result.changed)
    assertEquals(onB, fold(listOf(onA), listOf(onB)).getValue(onB.key))
  }

  @Test
  fun equalStampAndContentIsTheSameWriteAndChangesNothing() {
    val row = aggregate(movimiento(stamp = stamp(1)), movimientoTag("mov", "t1"))

    val result = row.mergedInto(row.copy())

    assertEquals(emptySet(), result.changed)
    assertEquals(row, result.aggregates.getValue(row.key))
  }

  @Test
  fun tieWithDifferentContentResolvesIdenticallyInEveryOrder() {
    val stamp = stamp(1, node = nodeA)
    val small = aggregate(movimiento(stamp = stamp, montoMinor = 100))
    val large = aggregate(movimiento(stamp = stamp, montoMinor = 900))

    val first = SyncMerge.winner(small, large)
    val second = SyncMerge.winner(large, small)

    assertEquals(first, second)
    assertNotEquals(
        CanonicalContent.hash(sequenceOf(small)),
        CanonicalContent.hash(sequenceOf(large)),
    )
  }

  @Test
  fun tieOnAChildSetResolvesIdenticallyInEveryOrder() {
    val stamp = stamp(1, node = nodeA)
    val withTag = aggregate(movimiento(stamp = stamp), movimientoTag("mov", "t1"))
    val without = aggregate(movimiento(stamp = stamp))

    assertEquals(SyncMerge.winner(withTag, without), SyncMerge.winner(without, withTag))
  }

  @Test
  fun mergeDoesNotMutateItsInputs() {
    val local = aggregate(movimiento(stamp = stamp(1)), movimientoTag("mov", "t1"))
    val localMap = localOf(local)
    val localSnapshot = localMap.toMap()
    val incoming = listOf(aggregate(movimiento(stamp = stamp(2))))

    val result = SyncMerge.merge(localMap, incoming.asSequence())

    assertEquals(localSnapshot, localMap)
    assertEquals(local, localMap.getValue(local.key))
    assertNotEquals(localMap, result.aggregates)
  }

  @Test
  fun changedListsOnlyKeysWhoseAggregateDiffersFromLocal() {
    val kept = aggregate(movimiento("kept", stamp(5)))
    val replaced = aggregate(movimiento("replaced", stamp(1)))
    val added = aggregate(movimiento("added", stamp(1)))

    val result =
        SyncMerge.merge(
            localOf(kept, replaced),
            sequenceOf(
                aggregate(movimiento("kept", stamp(1))),
                aggregate(movimiento("replaced", stamp(2))),
                added,
            ),
        )

    assertEquals(setOf(replaced.key, added.key), result.changed)
  }

  @Test
  fun aKeyThatEndsUpIdenticalToLocalIsNotChanged() {
    val local = aggregate(movimiento(stamp = stamp(1)))
    val newer = aggregate(movimiento(stamp = stamp(2), montoMinor = 7))

    val result =
        SyncMerge.merge(localOf(local), sequenceOf(newer, local.copy(), local.copy(), newer.copy()))

    assertEquals(setOf(local.key), result.changed)
  }

  @Test
  fun lawsHoldOnGeneratedAggregates() {
    for (seed in 1..SEEDS) {
      val gen = Generator(seed, withSeedAndSystem = true)
      val a = gen.file()
      val b = gen.file()
      val c = gen.file()
      val context = "seed $seed"

      assertEquals(fold(a, b).hash(), fold(b, a).hash(), "commutative, $context")
      assertEquals(
          SyncMerge.merge(fold(a, b), fold(c).values.asSequence()).aggregates.hash(),
          SyncMerge.merge(fold(a), fold(b, c).values.asSequence()).aggregates.hash(),
          "associative, $context",
      )
      assertEquals(fold(a, b, c).hash(), fold(c, a, b).hash(), "any order, $context")
      val once = fold(a)
      val twice = SyncMerge.merge(once, a.asSequence())
      assertEquals(once.hash(), twice.aggregates.hash(), "idempotent, $context")
      assertEquals(emptySet(), twice.changed, "idempotent changed, $context")
      assertEquals(once.hash(), SyncMerge.merge(once, once.values.asSequence()).aggregates.hash())
    }
  }

  @Test
  fun lawsHoldStructurallyWhenNothingIsSeedOrSystem() {
    for (seed in 1..SEEDS) {
      val gen = Generator(seed, withSeedAndSystem = false)
      val a = gen.file()
      val b = gen.file()
      val c = gen.file()

      assertEquals(fold(a, b), fold(b, a), "commutative, seed $seed")
      assertEquals(
          SyncMerge.merge(fold(a, b), fold(c).values.asSequence()).aggregates,
          SyncMerge.merge(fold(a), fold(b, c).values.asSequence()).aggregates,
          "associative, seed $seed",
      )
    }
  }

  @Test
  fun foldingFilesSplitAtRandomBoundariesEqualsFoldingThemWhole() {
    for (seed in 1..SEEDS) {
      val gen = Generator(seed, withSeedAndSystem = true)
      val everything = List(SPLIT_FILES) { gen.file() }.flatten()
      val whole = fold(everything)

      val split = gen.splitAtRandomBoundaries(everything)
      val shuffledSplit = gen.splitAtRandomBoundaries(gen.shuffled(everything))

      assertEquals(whole.hash(), fold(*split.toTypedArray()).hash(), "split, seed $seed")
      assertEquals(whole.hash(), fold(*shuffledSplit.toTypedArray()).hash(), "shuffled, seed $seed")
      assertEquals(
          whole.hash(),
          fold(*split.reversed().toTypedArray()).hash(),
          "reversed, seed $seed",
      )
    }
  }

  @Test
  fun generatedMergeKeepsEveryKeyAndNeverMutatesItsInputs() {
    for (seed in 1..SEEDS) {
      val gen = Generator(seed, withSeedAndSystem = true)
      val local = fold(gen.file())
      val localSnapshot = local.toMap()
      val incoming = gen.file()

      val result = SyncMerge.merge(local, incoming.asSequence())

      assertEquals(localSnapshot, local, "local untouched, seed $seed")
      assertEquals(local.keys + incoming.map { it.key }, result.aggregates.keys, "seed $seed")
      assertEquals(
          result.aggregates.keys.filter { result.aggregates[it] != local[it] }.toSet(),
          result.changed,
          "changed, seed $seed",
      )
    }
  }

  private inner class Generator(seed: Int, private val withSeedAndSystem: Boolean) {
    private val random = Random(seed)
    private val nodes = listOf(nodeA, nodeB, "00000000000000c3")

    fun file(): List<SyncAggregate> = List(random.nextInt(0, MAX_FILE_SIZE)) { generate() }

    fun <T> shuffled(items: List<T>): List<T> = items.shuffled(random)

    fun <T> splitAtRandomBoundaries(items: List<T>): List<List<T>> {
      val chunks = mutableListOf<List<T>>()
      var start = 0
      while (start < items.size) {
        val end = minOf(items.size, start + random.nextInt(1, MAX_CHUNK))
        chunks += items.subList(start, end)
        start = end
      }
      return chunks
    }

    // A tiny millis and counter range makes equal and near-equal stamps, so ties are generated too.
    private fun stampText(): String {
      if (withSeedAndSystem && random.nextInt(SEED_ODDS) == 0) return seedStamp
      return stamp(random.nextLong(0, 5), random.nextInt(0, 3), nodes.random(random))
    }

    private fun generate(): SyncAggregate {
      val stamp = stampText()
      val deleted = stamp != seedStamp && random.nextInt(TOMBSTONE_ODDS) == 0
      val id = random.nextInt(1, IDS + 1)
      val root =
          when (random.nextInt(ROOT_KINDS)) {
            0 -> movimiento("mov$id", stamp, deleted, random.nextLong(0, 3))
            1 -> categoryRoot(id, stamp, deleted)
            2 -> etiqueta("tag$id", "n${random.nextInt(2)}", stamp)
            3 -> cuenta("cue$id", "n${random.nextInt(2)}", stamp, deleted)
            4 -> presupuesto("pre$id", "cat${random.nextInt(2)}", stamp)
            else -> preference("m${random.nextInt(2)}", stamp)
          }
      if (root !is MovimientoRow || deleted) return aggregate(root)
      val tags = (1..TAGS).filter { random.nextBoolean() }.shuffled(random)
      return aggregate(
          root,
          *tags.mapIndexed { i, t -> movimientoTag(root.id, "t$t", i.toLong()) }.toTypedArray(),
      )
    }

    private fun categoryRoot(id: Int, stamp: String, deleted: Boolean): CategoriaRow {
      val system = withSeedAndSystem && random.nextBoolean()
      return categoria(
          id = if (system) "sys$id" else "cat$id",
          nombre = "n${random.nextInt(3)}",
          origen = if (system) "sistema" else "usuario",
          oculta = random.nextLong(0, 2),
          stamp = stamp,
          deleted = deleted && !system,
      )
    }
  }

  private companion object {
    const val BASE_MILLIS = 1_767_261_600_000L
    const val SEEDS = 200
    const val SPLIT_FILES = 3
    const val MAX_FILE_SIZE = 14
    const val MAX_CHUNK = 6
    const val IDS = 3
    const val TAGS = 3
    const val ROOT_KINDS = 6
    const val SEED_ODDS = 6
    const val TOMBSTONE_ODDS = 4
  }
}
