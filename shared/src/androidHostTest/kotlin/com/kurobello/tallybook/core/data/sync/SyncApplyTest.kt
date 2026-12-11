package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SyncApplyTest {

  @Test
  fun `a foreign row inserts then updates and a tombstone beats an older edit`() = applying {
    apply(change("c1", movimientoAggregate("mov-a", foreignStamp(1), descripcion = "first")))
    assertEquals("first", stored("mov-a").descripcion)

    apply(change("c2", movimientoAggregate("mov-a", foreignStamp(5), descripcion = "second")))
    assertEquals("second", stored("mov-a").descripcion)

    val tombstone = foreignStamp(7)
    apply(change("c3", movimientoAggregate("mov-a", tombstone, deleted = tombstone)))
    assertEquals(tombstone, stored("mov-a").deletedAt)

    apply(change("c4", movimientoAggregate("mov-a", foreignStamp(6), descripcion = "older edit")))
    assertEquals(tombstone, stored("mov-a").deletedAt)
  }

  @Test
  fun `an edit stamped after a tombstone revives the row`() = applying {
    val tombstone = foreignStamp(3)
    apply(change("c1", movimientoAggregate("mov-a", tombstone, deleted = tombstone)))

    apply(change("c2", movimientoAggregate("mov-a", foreignStamp(4), descripcion = "revived")))

    assertNull(stored("mov-a").deletedAt)
    assertEquals("revived", stored("mov-a").descripcion)
  }

  @Test
  fun `a base then a change apply in order whatever the order of the list`() = applying {
    val base =
        base(
            "base-1",
            listOf(movimientoAggregate("mov-a", foreignStamp(1), descripcion = "base")),
            manifest = listOf("chg-0"),
        )
    val change = change("chg-1", movimientoAggregate("mov-a", foreignStamp(2), descripcion = "chg"))

    val commit = success(apply(batch(listOf(change, base), covered = mapOf("chg-0" to Change))))

    assertEquals(1, commit.written)
    assertEquals("chg", stored("mov-a").descripcion)
    assertEquals(
        mapOf("base-1" to Base, "chg-1" to Change, "chg-0" to Change),
        fixture.stateStore.appliedFiles(),
    )
    assertEquals(setOf("chg-0"), fixture.stateStore.baseManifest("base-1"))
  }

  @Test
  fun `a local unpublished edit that loses is overwritten and never published`() = applying {
    fixture.write(movimientoAggregate("mov-a", ownStamp(1), descripcion = "local"))
    assertEquals(setOf(AggregateKey("movimiento", "mov-a")), fixture.outbox())

    apply(change("c1", movimientoAggregate("mov-a", foreignStamp(5), descripcion = "remote")))

    assertEquals("remote", stored("mov-a").descripcion)
    assertEquals(emptySet(), fixture.outbox())
    assertNull(success(fixture.store.captureChanges()))
  }

  @Test
  fun `a local unpublished edit that wins keeps its key and publishes`() = applying {
    fixture.write(movimientoAggregate("mov-a", ownStamp(9), descripcion = "local"))

    val commit =
        success(
            apply(change("c1", movimientoAggregate("mov-a", foreignStamp(2), descripcion = "old")))
        )

    assertEquals(0, commit.written)
    assertEquals("local", stored("mov-a").descripcion)
    val capture = checkNotNull(success(fixture.store.captureChanges()))
    assertEquals(listOf(AggregateKey("movimiento", "mov-a")), capture.aggregates.map { it.key })
  }

  @Test
  fun `a local write after an apply is stamped above every applied row`() = applying {
    val ahead =
        Instant.fromEpochMilliseconds(
            wall.now().toEpochMilliseconds() + 5.minutes.inWholeMilliseconds
        )
    val incoming = ChangeStamp.of(ahead.toEpochMilliseconds(), 7, FOREIGN_NODE)
    assertTrue(clock.next() < incoming)

    apply(change("c1", movimientoAggregate("mov-a", incoming.value)))

    assertTrue(clock.next() > incoming)
  }

  @Test
  fun `a stamp past the bound rolls everything back`() = applying {
    fixture.write(movimientoAggregate("mov-local", ownStamp(1)))
    val outboxBefore = fixture.outbox()
    val rowsBefore = fixture.stamps()
    val tooFar = wall.now() + 40.minutes
    val file =
        base(
            "base-bad",
            listOf(
                movimientoAggregate("mov-ok", foreignStamp(1)),
                movimientoAggregate("mov-far", stampAt(tooFar)),
            ),
        )

    val outcome = apply(file)

    val failure = assertIs<DataOutcome.Failure>(outcome)
    assertIs<ReceiveBoundViolation>(assertIs<DataError.Local>(failure.error).cause)
    assertEquals(rowsBefore, fixture.stamps())
    assertEquals(outboxBefore, fixture.outbox())
    assertEquals(emptyMap(), fixture.stateStore.appliedFiles())
    assertEquals(emptySet(), fixture.stateStore.baseManifest("base-bad"))
  }

  @Test
  fun `a failing repair rolls the merge, the outbox and the applied set back`() = applying {
    fixture.write(movimientoAggregate("mov-local", ownStamp(1), descripcion = "local"))
    val rowsBefore = fixture.stamps()
    val outboxBefore = fixture.outbox()

    val outcome =
        apply(
            change(
                "c1",
                movimientoAggregate("mov-local", foreignStamp(9)),
                movimientoAggregate("mov-new", foreignStamp(2)),
            ),
            repairs = { database, _ ->
              database.upsertAggregateRaw(movimientoAggregate("mov-repair", ownStamp(20)))
              error("repair failed")
            },
        )

    assertIs<DataOutcome.Failure>(outcome)
    assertEquals(rowsBefore, fixture.stamps())
    assertEquals(outboxBefore, fixture.outbox())
    assertEquals(emptyMap(), fixture.stateStore.appliedFiles())
  }

  @Test
  fun `repairs run only when passed and in the same commit as the merge`() = applying {
    var calls = 0

    apply(change("c1", movimientoAggregate("mov-a", foreignStamp(1))))
    assertEquals(0, calls)

    val commit =
        success(
            apply(
                change(
                    "c2",
                    movimientoAggregate("mov-b", foreignStamp(2)),
                    movimientoAggregate("mov-c", foreignStamp(3)),
                ),
                repairs = { database, repairClock ->
                  calls++
                  database.upsertAggregateRaw(
                      movimientoAggregate("mov-repair", repairClock.next().value)
                  )
                  1
                },
            )
        )

    assertEquals(1, calls)
    assertEquals(2, commit.written)
    assertEquals(1, commit.repaired)
    assertNotNull(stored("mov-repair"))
    assertEquals(setOf(AggregateKey("movimiento", "mov-repair")), fixture.outbox())
    assertTrue("c2" in fixture.stateStore.appliedFiles())
  }

  @Test
  fun `a repair that rewrites a row the merge wrote keeps its key in the outbox`() = applying {
    apply(
        change("c1", movimientoAggregate("mov-a", foreignStamp(1))),
        repairs = { database, repairClock ->
          database.upsertAggregateRaw(movimientoAggregate("mov-a", repairClock.next().value))
          1
        },
    )

    assertEquals(setOf(AggregateKey("movimiento", "mov-a")), fixture.outbox())
    assertTrue(stored("mov-a").updatedAt.endsWith(OWN_NODE))
  }

  @Test
  fun `runRepairs runs in a transaction of its own and rolls back on failure`() = applying {
    val written =
        success(
            fixture.store.runRepairs(clock) { database, repairClock ->
              database.upsertAggregateRaw(movimientoAggregate("mov-r", repairClock.next().value))
              1
            }
        )
    assertEquals(1, written)
    assertNotNull(stored("mov-r"))

    val failed =
        fixture.store.runRepairs(clock) { database, repairClock ->
          database.upsertAggregateRaw(movimientoAggregate("mov-s", repairClock.next().value))
          error("boom")
        }

    assertIs<DataOutcome.Failure>(failed)
    assertEquals(setOf("movimiento:mov-r"), fixture.stamps().keys)
  }

  @Test
  fun `the applied set and the manifest commit with the rows and a rejoin leaves the outbox empty`() =
      applying {
        val own = movimientoAggregate("mov-own", ownStamp(4), descripcion = "mine")
        val earlier = base("base-own", listOf(own), node = OWN_NODE, manifest = listOf("chg-own"))

        apply(batch(listOf(earlier), covered = mapOf("chg-own" to Change)))

        assertEquals("mine", stored("mov-own").descripcion)
        assertEquals(emptySet(), fixture.outbox())
        assertNull(success(fixture.store.captureChanges()))
        assertEquals(
            mapOf("base-own" to Base, "chg-own" to Change),
            fixture.stateStore.appliedFiles(),
        )
        assertEquals(setOf("chg-own"), fixture.stateStore.baseManifest("base-own"))
      }

  @Test
  fun `applying the same batch twice writes nothing the second time`() = applying {
    val file =
        change(
            "c1",
            movimientoAggregate("mov-a", foreignStamp(1)),
            cuentaAggregate("cue-a", foreignStamp(2)),
        )
    assertEquals(2, success(apply(file)).written)
    val rows = fixture.stamps()

    val again = success(apply(file))

    assertEquals(0, again.written)
    assertEquals(rows, fixture.stamps())
    assertEquals(emptySet(), fixture.outbox())
    assertEquals(mapOf("c1" to Change), fixture.stateStore.appliedFiles())
  }

  @Test
  fun `a query over movimiento emits once after the commit`() = applying {
    var emissions = 0
    val job =
        CoroutineScope(Dispatchers.Unconfined).launch {
          fixture.database.movimientoQueries
              .selectAllMovimientos()
              .asFlow()
              .mapToList(Dispatchers.Unconfined)
              .collect { emissions++ }
        }
    assertEquals(1, emissions)

    apply(
        change(
            "c1",
            movimientoAggregate("mov-a", foreignStamp(1)),
            movimientoAggregate("mov-b", foreignStamp(2)),
            movimientoAggregate("mov-c", foreignStamp(3)),
        )
    )

    assertEquals(2, emissions)
    job.cancel()
  }

  @Test
  fun `SEED rows and system categoria names are not published`() = applying {
    fixture.write(
        categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema", nombre = "Local name")
    )
    fixture.clearOutbox()

    apply(
        change(
            "c1",
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema", nombre = "Remote name"),
            categoriaAggregate("cat-sys-new", SEED_STAMP, origen = "sistema"),
            categoriaAggregate(
                "cat-sys-edit",
                foreignStamp(3),
                origen = "sistema",
                nombre = "Edit",
            ),
        )
    )

    val categorias = fixture.database.selectAllAggregates().associate { it.key.id to it.root }
    assertEquals("Local name", (categorias.getValue("cat-sys") as CategoriaRow).nombre)
    assertTrue("cat-sys-new" in categorias)
    assertEquals(emptySet(), fixture.outbox())
    assertNull(success(fixture.store.captureChanges()))
  }

  @Test
  fun `child sets are replaced whole when a movimiento loses a tag`() = applying {
    fixture.write(
        movimientoAggregate(
            "mov-a",
            foreignStamp(1),
            children = listOf(etiquetaLink("mov-a", "tag-x", 0), etiquetaLink("mov-a", "tag-y", 1)),
        )
    )
    fixture.clearOutbox()

    apply(
        change(
            "c1",
            movimientoAggregate(
                "mov-a",
                foreignStamp(2),
                children = listOf(etiquetaLink("mov-a", "tag-x", 0)),
            ),
        )
    )

    assertEquals(
        listOf(etiquetaLink("mov-a", "tag-x", 0)),
        fixture.database.selectAllAggregates().single().children,
    )
  }

  @Test
  fun `a received base that is large is merged across chunks`() = applying {
    val rows = (1..450).map { movimientoAggregate("mov-%03d".format(it), foreignStamp(it)) }

    val commit = success(apply(base("base-big", rows)))

    assertEquals(450, commit.written)
    assertEquals(450, fixture.stamps().size)
    assertEquals(emptySet(), fixture.outbox())
  }

  @Test
  fun `a merged-in row that Drive later delivers leaves the outbox`() = applying {
    val row = movimientoAggregate("mov-guest", oldStamp(5), descripcion = "guest")
    success(fixture.store.mergeIn(sequenceOf(row)))
    assertEquals(setOf(row.key), fixture.outbox())

    val newer = movimientoAggregate("mov-guest", foreignStamp(8), descripcion = "drive")
    apply(change("c1", newer))

    assertEquals(emptySet(), fixture.outbox())
    assertEquals("drive", stored("mov-guest").descripcion)
  }

  private fun applying(block: suspend ApplyScope.() -> Unit) = withLocalStore { fixture ->
    fixture.stateStore.create("subject-A", AssociationState.Ready)
    val wall = FixedClock(Instant.parse("2026-06-01T12:00:00Z"))
    val clock = HybridChangeClock(wall, OwnNode)
    clock.prepare { DataOutcome.Success(fixture.maxStamp()) }
    ApplyScope(fixture, wall, clock).block()
  }

  private class FixedClock(private val now: Instant) : Clock {
    override fun now(): Instant = now
  }

  private object OwnNode : InstallationIdRepository {
    override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
  }

  private class ApplyScope(
      val fixture: SyncLocalStoreFixture,
      val wall: Clock,
      val clock: ChangeClock,
  ) {
    fun batch(files: List<ReceivedFile>, covered: Map<String, SyncFileKind> = emptyMap()) =
        ApplyBatch(files, covered, StampBound.limit(wall.now()))

    suspend fun apply(file: ReceivedFile, repairs: Repairs? = null) =
        apply(batch(listOf(file)), repairs)

    suspend fun apply(batch: ApplyBatch, repairs: Repairs? = null) =
        fixture.store.apply(batch, clock, repairs)

    fun <T> success(outcome: DataOutcome<T>): T =
        when (outcome) {
          is DataOutcome.Success -> outcome.data
          is DataOutcome.Failure -> throw AssertionError("Expected success", outcome.error)
        }

    fun stored(id: String): MovimientoRow =
        fixture.database.selectRawByIds(SyncTables.Movimiento, listOf(id)).single() as MovimientoRow

    fun stampAt(instant: Instant): String =
        ChangeStamp.of(instant.toEpochMilliseconds(), 0, FOREIGN_NODE).value
  }
}

private typealias Repairs = (TallybookDatabase, ChangeClock) -> Int

private val Base = SyncFileKind.Base
private val Change = SyncFileKind.Change
private val DATASET = checkNotNull(DatasetId.parse("dataset-1"))
private val CREATED = Instant.parse("2026-06-01T12:00:00Z")

private fun change(
    id: String,
    vararg aggregates: SyncAggregate,
    node: String = FOREIGN_NODE,
): ReceivedFile =
    ReceivedFile(
        id,
        Change,
        SyncEnvelope(
            schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
            datasetId = DATASET,
            ownerSubject = "subject-A",
            node = node,
            createdAt = CREATED,
            aggregates = aggregates.sortedBy { it.key },
        ),
    )

private fun base(
    id: String,
    aggregates: List<SyncAggregate>,
    node: String = FOREIGN_NODE,
    manifest: List<String> = emptyList(),
): ReceivedFile =
    ReceivedFile(
        id,
        Base,
        SyncEnvelope(
            schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
            datasetId = DATASET,
            ownerSubject = "subject-A",
            node = node,
            createdAt = CREATED,
            aggregates = aggregates.sortedBy { it.key },
            base =
                SyncBaseInfo(
                    manifest = manifest,
                    supersedes = emptyList(),
                    contentHash =
                        CanonicalContent.hash(aggregates.sortedBy { it.key }.asSequence()),
                ),
        ),
    )
