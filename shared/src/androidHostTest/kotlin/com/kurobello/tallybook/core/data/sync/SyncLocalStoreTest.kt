package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers

class SyncLocalStoreTest {

  @Test
  fun `the test database runs in WAL journal mode`() = withLocalStore { fixture ->
    assertEquals("wal", fixture.journalMode())
  }

  @Test
  fun `localHash equals the canonical hash of a full capture and ignores SEED rows`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate(
                "mov-b",
                ownStamp(2),
                children = listOf(etiquetaLink("mov-b", "tag-a", 0)),
            ),
            movimientoAggregate("mov-a", ownStamp(1)),
            categoriaAggregate("cat-usr", ownStamp(3)),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
        )

        val capture = success(fixture.store.captureBase())
        val hash = success(fixture.store.localHash())

        assertEquals(CanonicalContent.hash(capture.aggregates.asSequence()), hash.hash)
        assertEquals(
            listOf("categoria:cat-usr", "movimiento:mov-a", "movimiento:mov-b"),
            capture.aggregates.map { "${it.key.table}:${it.key.id}" },
        )
        assertEquals(4, hash.outboxSize)

        fixture.write(categoriaAggregate("cat-sys-2", SEED_STAMP, origen = "sistema"))
        assertEquals(hash.hash, success(fixture.store.localHash()).hash)
      }

  @Test
  fun `captureForAssociation keeps every row but the SEED system categorias`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate("mov-a", ownStamp(1)),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
            categoriaAggregate("cat-sys-edited", ownStamp(2), origen = "sistema"),
            categoriaAggregate("cat-legacy", SEED_STAMP),
            cuentaAggregate("cuenta_efectivo_cop", SEED_STAMP),
        )

        val capture = success(fixture.database.captureForAssociation(Dispatchers.Unconfined))

        assertEquals(
            listOf("cat-legacy", "cat-sys-edited", "cuenta_efectivo_cop", "mov-a"),
            capture.map { it.key.id },
        )
      }

  @Test
  fun `captureBase returns the stamps of the outbox keys`() = withLocalStore { fixture ->
    fixture.write(
        movimientoAggregate("mov-a", ownStamp(1)),
        categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
    )

    val capture = success(fixture.store.captureBase())

    assertEquals(
        mapOf(
            AggregateKey("categoria", "cat-sys") to ChangeStamp.SEED,
            AggregateKey("movimiento", "mov-a") to ChangeStamp.parse(ownStamp(1)),
        ),
        capture.outboxKeys,
    )
  }

  @Test
  fun `captureChanges keeps every non-SEED key whatever its node and drops SEED and vanished keys`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate(
                "mov-own",
                ownStamp(1),
                children = listOf(etiquetaLink("mov-own", "tag-a", 0)),
            ),
            movimientoAggregate("mov-foreign", foreignStamp(2)),
            categoriaAggregate("cat-seed", SEED_STAMP, origen = "sistema"),
            cuentaAggregate("cue-gone", ownStamp(3)),
        )
        fixture.database.deleteAllRaw(SyncTables.Cuenta)
        assertEquals(4, fixture.outbox().size)

        val capture = checkNotNull(success(fixture.store.captureChanges()))

        val own = AggregateKey("movimiento", "mov-own")
        val foreign = AggregateKey("movimiento", "mov-foreign")
        val gone = AggregateKey("cuenta", "cue-gone")
        assertEquals(listOf(foreign, own), capture.aggregates.map { it.key })
        assertEquals(1, capture.aggregates.single { it.key == own }.children.size)
        assertEquals(
            mapOf(
                own to ChangeStamp.parse(ownStamp(1)),
                foreign to ChangeStamp.parse(foreignStamp(2)),
            ),
            capture.outboxKeys,
        )
        assertEquals(setOf(own, foreign), fixture.outbox())
        assertTrue(gone !in fixture.outbox())
      }

  @Test
  fun `captureChanges drops keys whose row vanished and SEED writes and then returns null`() =
      withLocalStore { fixture ->
        fixture.write(
            cuentaAggregate("cue-gone", ownStamp(3)),
            categoriaAggregate("cat-seed", SEED_STAMP, origen = "sistema"),
        )
        fixture.database.deleteAllRaw(SyncTables.Cuenta)

        assertNull(success(fixture.store.captureChanges()))
        assertEquals(emptySet(), fixture.outbox())
      }

  @Test
  fun `captureChanges does not need the node`() = withLocalStore { fixture ->
    fixture.write(movimientoAggregate("mov-old", foreignStamp(2)))
    val store =
        SyncLocalStore(
            fixture.database,
            fixture.stateStore,
            Dispatchers.Unconfined,
            { DataOutcome.Failure(DataError.InvalidInput("no node")) },
        )

    val capture = checkNotNull(success(store.captureChanges()))

    assertEquals(listOf(AggregateKey("movimiento", "mov-old")), capture.aggregates.map { it.key })
  }

  @Test
  fun `rows of an unrelated old node merged in stay in the outbox and publish until acknowledged`() =
      withLocalStore { fixture ->
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        val stamp = ChangeStamp.of(1_700_000_000_000, 0, OLD_NODE)
        val guest =
            listOf(
                movimientoAggregate("mov-guest-1", stamp.value),
                movimientoAggregate(
                    "mov-guest-2",
                    ChangeStamp.of(1_700_000_000_001, 0, OLD_NODE).value,
                ),
            )

        success(fixture.store.mergeIn(guest.asSequence()))

        val capture = checkNotNull(success(fixture.store.captureChanges()))
        assertEquals(guest.map { it.key }, capture.aggregates.map { it.key })
        assertEquals(guest.map { it.key }.toSet(), fixture.outbox())
        fixture.stateStore.stage(
            StagedFile("change-1", SyncFileKind.Change, Digests("sha", "md5", 10)),
            capture.outboxKeys,
            plan = null,
        )
        fixture.stateStore.acknowledgeStaged(Instant.fromEpochMilliseconds(1_800_000_000_000))
        assertEquals(emptySet(), fixture.outbox())
        assertNull(success(fixture.store.captureChanges()))
      }

  @Test
  fun `restampForSync stamps every non-system SEED row above the stored maximum`() =
      withLocalStore { fixture ->
        fixture.write(
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
            categoriaAggregate("cat-legacy", SEED_STAMP),
            cuentaAggregate("cue-cash", SEED_STAMP),
            cuentaAggregate("cue-own", ownStamp(10)),
            movimientoAggregate("mov-legacy", SEED_STAMP, deleted = SEED_STAMP),
            movimientoAggregate("mov-real", ownStamp(11)),
            SyncAggregate.of(DatasetPreferenceRow(1, "COP", SEED_STAMP)),
        )
        val storedMax = checkNotNull(fixture.maxStamp())
        val clock = TestChangeClock(startEpochMillis = 1_800_000_000_000, node = OWN_NODE)

        val restamped = success(fixture.store.restampForSync(clock))

        assertEquals(4, restamped)
        assertEquals(4, clock.issuedStamps.size)
        assertTrue(clock.issuedStamps.all { it > storedMax })
        val stamps = fixture.stamps()
        assertEquals(SEED_STAMP, stamps.getValue("categoria:cat-sys"))
        assertEquals(ownStamp(10), stamps.getValue("cuenta:cue-own"))
        assertEquals(ownStamp(11), stamps.getValue("movimiento:mov-real"))
        val fresh =
            listOf(
                    "categoria:cat-legacy",
                    "cuenta:cue-cash",
                    "movimiento:mov-legacy",
                    "dataset_preference:1",
                )
                .map { stamps.getValue(it) }
        assertEquals(clock.issuedStamps.map { it.value }.toSet(), fresh.toSet())
        val tombstone =
            fixture.database.selectRawByIds(SyncTables.Movimiento, listOf("mov-legacy")).single()
                as MovimientoRow
        assertEquals(tombstone.updatedAt, tombstone.deletedAt)
        assertNotEquals(SEED_STAMP, tombstone.deletedAt)
      }

  @Test
  fun `restampForSync enqueues what it stamped and a second run changes nothing`() =
      withLocalStore { fixture ->
        fixture.write(
            cuentaAggregate("cue-cash", SEED_STAMP),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
        )
        fixture.clearOutbox()
        val clock = TestChangeClock(node = OWN_NODE)

        assertEquals(1, success(fixture.store.restampForSync(clock)))
        assertEquals(setOf(AggregateKey("cuenta", "cue-cash")), fixture.outbox())

        assertEquals(0, success(fixture.store.restampForSync(clock)))
        assertEquals(1, clock.issuedStamps.size)
      }

  @Test
  fun `mergeIn keeps the higher stamp and enqueues only what it wrote`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate("mov-keep", ownStamp(9), descripcion = "local"),
            movimientoAggregate("mov-lose", ownStamp(1), descripcion = "local"),
            movimientoAggregate("mov-same", ownStamp(5), descripcion = "local"),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema", nombre = "Local name"),
        )
        fixture.clearOutbox()

        val outcome =
            fixture.store.mergeIn(
                sequenceOf(
                    movimientoAggregate("mov-keep", foreignStamp(2), descripcion = "older"),
                    movimientoAggregate(
                        "mov-lose",
                        foreignStamp(7),
                        descripcion = "remote",
                        children = listOf(etiquetaLink("mov-lose", "tag-a", 0)),
                    ),
                    movimientoAggregate("mov-same", ownStamp(5), descripcion = "local"),
                    movimientoAggregate("mov-new", foreignStamp(3)),
                    categoriaAggregate(
                        "cat-sys",
                        SEED_STAMP,
                        origen = "sistema",
                        nombre = "Remote name",
                    ),
                )
            )

        assertEquals(DataOutcome.Success(Unit), outcome)
        val stored = fixture.database.selectAllAggregates().associateBy { it.key.id }
        assertEquals("local", (stored.getValue("mov-keep").root as MovimientoRow).descripcion)
        val lose = stored.getValue("mov-lose")
        assertEquals("remote", (lose.root as MovimientoRow).descripcion)
        assertEquals(foreignStamp(7), lose.root.updatedAt)
        assertEquals(listOf(etiquetaLink("mov-lose", "tag-a", 0)), lose.children)
        assertEquals("Local name", (stored.getValue("cat-sys").root as CategoriaRow).nombre)
        assertEquals(
            setOf(AggregateKey("movimiento", "mov-lose"), AggregateKey("movimiento", "mov-new")),
            fixture.outbox(),
        )
      }

  @Test
  fun `mergeIn replaces the child set and applies the last of repeated keys`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate(
                "mov-a",
                ownStamp(1),
                children =
                    listOf(etiquetaLink("mov-a", "tag-x", 0), etiquetaLink("mov-a", "tag-y", 1)),
            )
        )

        success(
            fixture.store.mergeIn(
                sequenceOf(
                    movimientoAggregate(
                        "mov-a",
                        foreignStamp(2),
                        children = listOf(etiquetaLink("mov-a", "tag-x", 0)),
                    ),
                    movimientoAggregate(
                        "mov-a",
                        foreignStamp(3),
                        children = listOf(etiquetaLink("mov-a", "tag-z", 0)),
                    ),
                )
            )
        )

        val stored = fixture.database.selectAllAggregates().single()
        assertEquals(foreignStamp(3), stored.root.updatedAt)
        assertEquals(listOf(etiquetaLink("mov-a", "tag-z", 0)), stored.children)
      }

  @Test
  fun `replaceWith swaps the whole dataset and leaves the outbox empty`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate("mov-old", ownStamp(1)),
            categoriaAggregate("cat-old", ownStamp(2)),
        )
        val incoming =
            listOf(
                categoriaAggregate("cat-new", foreignStamp(5)),
                movimientoAggregate(
                    "mov-new",
                    foreignStamp(4),
                    children = listOf(etiquetaLink("mov-new", "tag-a", 0)),
                ),
            )

        assertEquals(DataOutcome.Success(Unit), fixture.store.replaceWith(incoming.asSequence()))

        assertEquals(incoming, fixture.database.selectAllAggregates())
        assertEquals(emptySet(), fixture.outbox())
        assertEquals(
            CanonicalContent.hash(incoming.asSequence()),
            success(fixture.store.localHash()).hash,
        )
      }

  @Test
  fun `a failure while replacing leaves the destination and its outbox unchanged`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate(
                "mov-old",
                ownStamp(1),
                children = listOf(etiquetaLink("mov-old", "tag-a", 0)),
            ),
            categoriaAggregate("cat-old", ownStamp(2)),
        )
        val before = fixture.database.selectAllAggregates()
        val outboxBefore = fixture.outbox()
        val failing = sequence {
          yield(movimientoAggregate("mov-new", foreignStamp(4)))
          error("boom")
        }

        val outcome = fixture.store.replaceWith(failing)

        assertIs<DataError.Local>(assertIs<DataOutcome.Failure>(outcome).error)
        assertEquals(before, fixture.database.selectAllAggregates())
        assertEquals(outboxBefore, fixture.outbox())
      }

  @Test
  fun `a write committed during a capture is wholly out of it`() = withLocalStore { fixture ->
    fixture.write(
        movimientoAggregate("mov-a", ownStamp(1)),
        categoriaAggregate("cat-a", ownStamp(2)),
    )
    val writer = fixture.openWriter()
    var committed = false
    fixture.afterFirstMovimientoRead {
      writer.upsertAggregateRaw(categoriaAggregate("cat-late", ownStamp(9)))
      committed = true
    }

    val capture = success(fixture.store.captureBase())

    assertTrue(committed)
    assertEquals(
        listOf("categoria:cat-a", "movimiento:mov-a"),
        capture.aggregates.map { "${it.key.table}:${it.key.id}" },
    )
    assertTrue(AggregateKey("categoria", "cat-late") !in capture.outboxKeys)
    assertTrue(
        success(fixture.store.captureBase()).aggregates.any { it.key.id == "cat-late" },
        "the next capture sees the write",
    )
  }

  private fun <T> success(outcome: DataOutcome<T>): T =
      when (outcome) {
        is DataOutcome.Success -> outcome.data
        is DataOutcome.Failure -> throw AssertionError("Expected success", outcome.error)
      }
}
