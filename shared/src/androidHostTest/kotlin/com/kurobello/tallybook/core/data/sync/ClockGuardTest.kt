package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ClockGuardTest {

  @Test
  fun `check compares the device clock with the server time within ten minutes`() =
      withLocalStore { fixture ->
        data class Case(val name: String, val deviceOffset: Duration, val expected: ClockCheck)
        val cases =
            listOf(
                Case("in sync", Duration.ZERO, ClockCheck.Ok),
                Case("ahead just under", 10.minutes - 1.milliseconds, ClockCheck.Ok),
                Case("ahead exactly the tolerance", 10.minutes, ClockCheck.Ok),
                Case("ahead just over", 10.minutes + 1.milliseconds, ClockCheck.DeviceClockOff),
                Case("behind just under", -(10.minutes - 1.milliseconds), ClockCheck.Ok),
                Case("behind exactly the tolerance", -10.minutes, ClockCheck.Ok),
                Case("behind just over", -(10.minutes + 1.milliseconds), ClockCheck.DeviceClockOff),
                Case("a year ahead", 365.days, ClockCheck.DeviceClockOff),
            )

        cases.forEach { case ->
          val guard = guard(fixture, wall = ControllableClock(SERVER_TIME + case.deviceOffset))

          assertEquals(case.expected, guard.check(SERVER_TIME), case.name)
        }
      }

  @Test
  fun `check without a server time reaches no decision`() = withLocalStore { fixture ->
    val farOff = guard(fixture, wall = ControllableClock(SERVER_TIME + 365.days))

    assertEquals(ClockCheck.Unknown, farOff.check(null))
  }

  @Test
  fun `a device that wrote ahead then corrected its clock gets its unpublished rows restamped`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate("mov-published", at(SERVER_TIME - 1.hours)),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
            movimientoAggregate("mov-foreign", at(SERVER_TIME + 3.minutes, node = FOREIGN_NODE)),
        )
        fixture.clearOutbox()
        val near = at(SERVER_TIME + 5.minutes)
        val yearAhead = SERVER_TIME + 365.days
        fixture.write(
            movimientoAggregate("mov-near", near),
            cuentaAggregate("cue-ahead", at(yearAhead + 500.milliseconds)),
            movimientoAggregate("mov-ahead", at(yearAhead + 1_000.milliseconds)),
            movimientoAggregate(
                "mov-gone",
                at(yearAhead + 2_000.milliseconds),
                deleted = at(yearAhead + 2_000.milliseconds),
            ),
        )
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)
        assertTrue(clock.next() > ChangeStamp.parse(at(yearAhead)), "the clock follows the rows")
        val before = fixture.stamps()
        val outboxBefore = fixture.outbox()

        val restamped = success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME))

        assertEquals(3, restamped)
        val after = fixture.stamps()
        val repaired = listOf("cuenta:cue-ahead", "movimiento:mov-ahead", "movimiento:mov-gone")
        assertEquals(
            before.filterKeys { it !in repaired },
            after.filterKeys { it !in repaired },
            "nothing else changes: published, foreign, SEED and in-tolerance rows",
        )
        val fresh = repaired.map { ChangeStamp.parse(after.getValue(it)) }
        val limit = SERVER_TIME.toEpochMilliseconds() + TOLERANCE_MS
        assertEquals(fresh.sorted(), fresh, "the relative order of the rows is kept")
        assertEquals(3, fresh.toSet().size)
        assertTrue(fresh.all { it > ChangeStamp.parse(near) && it.epochMillis <= limit }, "$fresh")
        assertEquals(outboxBefore, fixture.outbox(), "restamped rows stay unpublished")
        val tombstone =
            fixture.database.selectRawByIds(SyncTables.Movimiento, listOf("mov-gone")).single()
                as MovimientoRow
        assertEquals(tombstone.updatedAt, tombstone.deletedAt)
        assertEquals(after.getValue("movimiento:mov-gone"), tombstone.deletedAt)

        val next = clock.next()
        assertTrue(next > checkNotNull(fixture.maxStamp()), "above every row in the database")
        assertTrue(next.epochMillis <= limit, "$next is at most server time plus the tolerance")
        assertEquals(0, success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME)))
      }

  @Test
  fun `without a remaining row the repaired stamps start at the server time plus the tolerance`() =
      withLocalStore { fixture ->
        val yearAhead = SERVER_TIME + 365.days
        fixture.write(
            movimientoAggregate("mov-b", at(yearAhead + 2_000.milliseconds)),
            movimientoAggregate("mov-a", at(yearAhead + 1_000.milliseconds)),
        )
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)

        assertEquals(2, success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME)))

        val stamps = fixture.stamps()
        val first = ChangeStamp.parse(stamps.getValue("movimiento:mov-a"))
        val second = ChangeStamp.parse(stamps.getValue("movimiento:mov-b"))
        assertTrue(first < second)
        assertEquals(SERVER_TIME.toEpochMilliseconds() + TOLERANCE_MS, first.epochMillis)
        assertEquals(first.epochMillis, second.epochMillis)
      }

  @Test
  fun `a repair with nothing ahead changes neither the rows nor the clock`() =
      withLocalStore { fixture ->
        fixture.write(
            movimientoAggregate("mov-ok", at(SERVER_TIME + 10.minutes)),
            movimientoAggregate("mov-old", at(SERVER_TIME - 2.days)),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
        )
        val before = fixture.stamps()
        val clock = TestChangeClock(node = OWN_NODE)

        val restamped = success(guard(fixture, clock).repairFutureStamps(SERVER_TIME))

        assertEquals(0, restamped)
        assertEquals(before, fixture.stamps())
        assertEquals(emptyList(), clock.resets)
        assertEquals(emptyList(), clock.issuedStamps)
      }

  @Test
  fun `with a verified base a future row outside the outbox fails the repair and rewrites nothing`() =
      withLocalStore { fixture ->
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        fixture.database.syncQueries.updateVerifiedBase("base-1")
        val published = SERVER_TIME + 365.days
        fixture.write(
            movimientoAggregate("mov-published", at(published)),
            movimientoAggregate("mov-unpublished", at(published + 1.days)),
        )
        fixture.database.syncQueries.deleteOutboxKey("movimiento", "mov-published")
        val before = fixture.stamps()
        val clock = TestChangeClock(node = OWN_NODE)

        val failure = failure(guard(fixture, clock).repairFutureStamps(SERVER_TIME))

        val violation = assertIs<FutureStampViolation>(assertIs<DataError.Local>(failure).cause)
        assertEquals(setOf(AggregateKey("movimiento", "mov-published")), violation.keys)
        assertEquals(before, fixture.stamps())
        assertEquals(emptyList(), clock.resets)
        assertEquals(emptyList(), clock.issuedStamps)
      }

  @Test
  fun `before the first verified base future rows outside the outbox are restamped`() =
      withLocalStore { fixture ->
        val yearAhead = SERVER_TIME + 365.days
        fixture.write(
            movimientoAggregate("mov-b", at(yearAhead + 1_000.milliseconds)),
            movimientoAggregate("mov-a", at(yearAhead)),
            categoriaAggregate("cat-sys", SEED_STAMP, origen = "sistema"),
        )
        fixture.clearOutbox()
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)

        val restamped = success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME))

        assertEquals(2, restamped)
        val stamps = fixture.stamps()
        val limit = SERVER_TIME.toEpochMilliseconds() + TOLERANCE_MS
        val fresh =
            listOf("movimiento:mov-a", "movimiento:mov-b").map {
              ChangeStamp.parse(stamps.getValue(it))
            }
        assertTrue(fresh[0] < fresh[1] && fresh.all { it.epochMillis <= limit }, "$fresh")
        assertEquals(SEED_STAMP, stamps.getValue("categoria:cat-sys"))
        assertEquals(
            setOf(AggregateKey("movimiento", "mov-a"), AggregateKey("movimiento", "mov-b")),
            fixture.outbox(),
            "the restamped rows join the outbox for the first base",
        )
        assertTrue(clock.next().epochMillis <= limit)
      }

  @Test
  fun `the repaired stamps land at the limit and are not flagged again`() =
      withLocalStore { fixture ->
        fixture.write(movimientoAggregate("mov-a", at(SERVER_TIME + 365.days)))
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)
        val limit = SERVER_TIME.toEpochMilliseconds() + TOLERANCE_MS

        assertEquals(1, success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME)))
        fixture.write(
            movimientoAggregate(
                "mov-b",
                ChangeStamp.of(clock.next().epochMillis, 0, OWN_NODE).value,
            )
        )

        assertEquals(
            limit,
            ChangeStamp.parse(fixture.stamps().getValue("movimiento:mov-a")).epochMillis,
        )
        assertEquals(0, success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME)))
        assertEquals(
            0,
            success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME + 1.seconds)),
            "a later server time only raises the limit",
        )
      }

  @Test
  fun `a stamp published nine minutes ahead is below every stamp after a repair`() =
      withLocalStore { fixture ->
        val published = at(SERVER_TIME + 9.minutes)
        fixture.write(movimientoAggregate("mov-published", published))
        fixture.clearOutbox()
        fixture.write(movimientoAggregate("mov-edited", at(SERVER_TIME + 25.minutes)))
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)

        assertEquals(1, success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME)))

        val stamps = fixture.stamps()
        assertEquals(published, stamps.getValue("movimiento:mov-published"))
        val restamped = ChangeStamp.parse(stamps.getValue("movimiento:mov-edited"))
        assertTrue(restamped > ChangeStamp.parse(published), "$restamped is above $published")
        assertTrue(clock.next() > ChangeStamp.parse(published))
      }

  @Test
  fun `a dataset without sync state has no verified base`() = withLocalStore { fixture ->
    fixture.write(movimientoAggregate("mov-a", at(SERVER_TIME + 365.days)))
    fixture.clearOutbox()

    assertEquals(1, success(guard(fixture).repairFutureStamps(SERVER_TIME)))
  }

  @Test
  fun `a future row whose stamp is staged for upload is not rewritten`() =
      withLocalStore { fixture ->
        val stamp = at(SERVER_TIME + 365.days)
        fixture.write(movimientoAggregate("mov-staged", stamp))
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        fixture.stateStore.stage(
            StagedFile("change-1", SyncFileKind.Change, Digests("sha", "md5", 10)),
            mapOf(AggregateKey("movimiento", "mov-staged") to ChangeStamp.parse(stamp)),
            plan = null,
        )
        val clock = TestChangeClock(node = OWN_NODE)

        val failure = failure(guard(fixture, clock).repairFutureStamps(SERVER_TIME))

        assertIs<FutureStampViolation>(assertIs<DataError.Local>(failure).cause)
        assertEquals(stamp, fixture.stamps().getValue("movimiento:mov-staged"))
        assertEquals(emptyList(), clock.resets)
      }

  @Test
  fun `a received row above the limit leaves own unpublished rows for the publisher to hold back`() =
      withLocalStore { fixture ->
        val foreign = at(SERVER_TIME + 20.minutes, node = FOREIGN_NODE)
        fixture.write(movimientoAggregate("mov-foreign", foreign))
        fixture.clearOutbox()
        fixture.write(movimientoAggregate("mov-own", at(SERVER_TIME + 365.days)))
        val before = fixture.stamps()
        val outboxBefore = fixture.outbox()
        val clock = TestChangeClock(node = OWN_NODE)

        assertEquals(0, success(guard(fixture, clock).repairFutureStamps(SERVER_TIME)))

        assertEquals(before, fixture.stamps())
        assertEquals(outboxBefore, fixture.outbox())
        assertEquals(emptyList(), clock.resets)
      }

  @Test
  fun `a foreign row inside the receive bound makes the repair wait until the time passes it`() =
      withLocalStore { fixture ->
        val foreign = at(SERVER_TIME + 12.minutes, node = FOREIGN_NODE)
        fixture.write(movimientoAggregate("mov-foreign", foreign))
        fixture.clearOutbox()
        fixture.write(movimientoAggregate("mov-own", at(SERVER_TIME + 365.days)))
        val before = fixture.stamps()
        val outboxBefore = fixture.outbox()
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)

        repeat(2) {
          assertEquals(0, success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME)))
          assertEquals(before, fixture.stamps(), "no updated_at changes")
          assertEquals(outboxBefore, fixture.outbox(), "no outbox growth")
        }

        val later = SERVER_TIME + 3.minutes
        assertEquals(
            1,
            success(guard(fixture, clock, ControllableClock(later)).repairFutureStamps(later)),
        )
        assertEquals(foreign, fixture.stamps().getValue("movimiento:mov-foreign"))
        assertTrue(
            ChangeStamp.parse(fixture.stamps().getValue("movimiento:mov-own")) >
                ChangeStamp.parse(foreign)
        )
      }

  @Test
  fun `a failure while restamping rolls every row back`() = withLocalStore { fixture ->
    val yearAhead = SERVER_TIME + 365.days
    fixture.write(
        movimientoAggregate("mov-a", at(yearAhead)),
        movimientoAggregate("mov-b", at(yearAhead + 1.hours)),
    )
    val before = fixture.stamps()
    val clock = FailingSecondStampClock()

    val failure = failure(guard(fixture, clock).repairFutureStamps(SERVER_TIME))

    assertIs<DataError.Local>(failure)
    assertEquals(before, fixture.stamps())
  }

  @Test
  fun `the repair sees this node's rows in every root table`() = withLocalStore { fixture ->
    val ahead =
        SyncTables.roots.map { table ->
          (SyncRowSamples.roots.getValue(table.name).first() as SyncRoot).also {
            fixture.database.upsertRaw(it)
          }
        }
    val clock = TestChangeClock(node = OWN_NODE)

    val restamped =
        success(guard(fixture, clock).repairFutureStamps(Instant.fromEpochMilliseconds(0)))

    assertEquals(ahead.size, restamped)
    ahead.forEach { row ->
      assertTrue(
          ChangeStamp.parse(fixture.stamps().getValue("${row.key.table}:${row.key.id}")) in
              clock.issuedStamps,
          "${row.key.table} is missing from selectStampsAbove",
      )
    }
  }

  @Test
  fun `merged-in rows of an old node in the outbox are restamped even with a base`() =
      withLocalStore { fixture ->
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        fixture.stateStore.recordListing(listOf("base-listed"))
        val received = at(SERVER_TIME - 1.hours, node = FOREIGN_NODE)
        fixture.write(movimientoAggregate("mov-received", received))
        fixture.clearOutbox()
        val yearAhead = SERVER_TIME + 365.days
        fixture.write(
            movimientoAggregate("mov-b", at(yearAhead + 1_000.milliseconds, node = OLD_NODE)),
            movimientoAggregate("mov-a", at(yearAhead, node = OLD_NODE)),
        )
        val wall = ControllableClock(SERVER_TIME)
        val clock = preparedClock(wall, fixture)
        val outboxBefore = fixture.outbox()

        val restamped = success(guard(fixture, clock, wall).repairFutureStamps(SERVER_TIME))

        assertEquals(2, restamped)
        val stamps = fixture.stamps()
        val limit = SERVER_TIME.toEpochMilliseconds() + TOLERANCE_MS
        val fresh =
            listOf("movimiento:mov-a", "movimiento:mov-b").map {
              ChangeStamp.parse(stamps.getValue(it))
            }
        assertTrue(fresh[0] < fresh[1] && fresh.all { it.epochMillis <= limit }, "$fresh")
        assertTrue(
            fresh.all { it.value.endsWith(OWN_NODE) },
            "restamped rows carry the clock's node",
        )
        assertEquals(received, stamps.getValue("movimiento:mov-received"))
        assertEquals(outboxBefore, fixture.outbox())
      }

  @Test
  fun `an applied foreign row ahead of the limit is left alone and only holds the floor`() =
      withLocalStore { fixture ->
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        fixture.database.syncQueries.updateVerifiedBase("base-1")
        fixture.write(
            movimientoAggregate("mov-applied", at(SERVER_TIME + 12.minutes, node = OLD_NODE))
        )
        fixture.clearOutbox()
        val before = fixture.stamps()
        val clock = TestChangeClock(node = OWN_NODE)

        assertEquals(0, success(guard(fixture, clock).repairFutureStamps(SERVER_TIME)))

        assertEquals(before, fixture.stamps())
        assertEquals(emptyList(), clock.resets)
      }

  @Test
  fun `an own row ahead outside the outbox fails with only a listed base and spares old-node rows`() =
      withLocalStore { fixture ->
        fixture.stateStore.create("subject-1", AssociationState.Ready)
        fixture.stateStore.recordListing(listOf("base-listed"))
        val ahead = SERVER_TIME + 365.days
        fixture.write(
            movimientoAggregate("mov-published", at(ahead)),
            movimientoAggregate("mov-guest", at(ahead + 1.days, node = OLD_NODE)),
        )
        fixture.database.syncQueries.deleteOutboxKey("movimiento", "mov-published")
        val before = fixture.stamps()
        val clock = TestChangeClock(node = OWN_NODE)

        val failure = failure(guard(fixture, clock).repairFutureStamps(SERVER_TIME))

        val violation = assertIs<FutureStampViolation>(assertIs<DataError.Local>(failure).cause)
        assertEquals(setOf(AggregateKey("movimiento", "mov-published")), violation.keys)
        assertEquals(before, fixture.stamps())
        assertEquals(emptyList(), clock.resets)
        assertEquals(emptyList(), clock.issuedStamps)
      }

  @Test
  fun `an old-node row staged at its stamp is not restamped`() = withLocalStore { fixture ->
    fixture.stateStore.create("subject-1", AssociationState.Ready)
    val stamp = at(SERVER_TIME + 365.days, node = OLD_NODE)
    fixture.write(movimientoAggregate("mov-staged", stamp))
    fixture.stateStore.stage(
        StagedFile("change-1", SyncFileKind.Change, Digests("sha", "md5", 10)),
        mapOf(AggregateKey("movimiento", "mov-staged") to ChangeStamp.parse(stamp)),
        plan = null,
    )
    val clock = TestChangeClock(node = OWN_NODE)

    assertEquals(0, success(guard(fixture, clock).repairFutureStamps(SERVER_TIME)))

    assertEquals(stamp, fixture.stamps().getValue("movimiento:mov-staged"))
    assertEquals(emptyList(), clock.resets)
  }

  private fun guard(
      fixture: SyncLocalStoreFixture,
      clock: ChangeClock = TestChangeClock(node = OWN_NODE),
      wall: Clock = ControllableClock(SERVER_TIME),
  ) = ClockGuard(wall, clock, fixture.store)

  private suspend fun preparedClock(
      wall: Clock,
      fixture: SyncLocalStoreFixture,
  ): HybridChangeClock =
      HybridChangeClock(wall, OwnNode).also {
        it.prepare { DataOutcome.Success(fixture.maxStamp()) }
      }

  private fun at(instant: Instant, node: String = OWN_NODE): String =
      ChangeStamp.of(instant.toEpochMilliseconds(), 0, node).value

  private fun <T> success(outcome: DataOutcome<T>): T =
      assertIs<DataOutcome.Success<T>>(outcome).data

  private fun failure(outcome: DataOutcome<*>): DataError =
      assertIs<DataOutcome.Failure>(outcome).error

  private class ControllableClock(private val now: Instant) : Clock {
    override fun now(): Instant = now
  }

  private object OwnNode : InstallationIdRepository {
    override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
  }

  /** Issues its first stamp normally and fails on the second, mid-transaction. */
  private class FailingSecondStampClock : ChangeClock {
    private var issued = 0

    override suspend fun prepare(
        storedMax: suspend () -> DataOutcome<ChangeStamp?>
    ): DataOutcome<Unit> = DataOutcome.Success(Unit)

    override fun next(): ChangeStamp {
      check(++issued == 1) { "disk full" }
      return ChangeStamp.of(SERVER_TIME.toEpochMilliseconds(), 0, OWN_NODE)
    }

    override suspend fun resetTo(now: Instant, floor: ChangeStamp?) = Unit

    override fun observe(stamp: ChangeStamp, bound: Instant): Boolean = true
  }

  private companion object {
    val SERVER_TIME: Instant = Instant.parse("2026-06-01T12:00:00Z")
    val TOLERANCE_MS = 10.minutes.inWholeMilliseconds
  }
}
