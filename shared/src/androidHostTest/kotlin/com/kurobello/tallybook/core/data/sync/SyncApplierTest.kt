package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.ChoiceReason
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.ListingInput
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTables
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking

private const val SECRET = "secret-descripcion"
private const val BATCH_LIMIT = 15L
private const val DECODED_PADDING = 100_000
private const val DECODED_LIMIT = 150_000L
private const val FILE_SIZE = 10L
private const val OVER_CAP = 6_000_000L
private val BASE = SyncFileKind.Base
private val CHANGE = SyncFileKind.Change

internal class SyncApplierTest {

  @Test
  fun `a foreign change is applied once and the second apply writes nothing`() = applying {
    val file = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))

    assertEquals(ApplyResult.Applied(1, 0, 0), applier().apply(listOf(file), CYCLE_NOW))
    val rows = fixture.stamps()
    assertEquals(mapOf("chg-1" to CHANGE), fixture.stateStore.appliedFiles())
    assertEquals(emptySet(), fixture.outbox())

    applier().apply(listOf(file), CYCLE_NOW)

    assertEquals(rows, fixture.stamps())
    assertEquals(emptySet(), fixture.outbox())
    assertEquals(
        listOf(SyncBreadcrumb.Apply(1), SyncBreadcrumb.ApplyDone(1, 0)),
        telemetry.crumbs.take(2),
    )
  }

  @Test
  fun `an empty input is nothing to apply`() = applying {
    assertEquals(ApplyResult.NothingToApply, applier().apply(emptyList(), CYCLE_NOW))
    assertEquals(emptyList(), telemetry.crumbs)
  }

  @Test
  fun `a base covers its changes without downloading them and records its manifest`() = applying {
    val covered = writer.change("chg-1", movimientoAggregate("mov-covered", foreignStamp(2)))
    val base =
        writer.base(
            "base-1",
            listOf(movimientoAggregate("mov-a", foreignStamp(3))),
            manifest = listOf("chg-1", "chg-unlisted", "base-old"),
        )
    val uncovered = writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(4)))

    val result =
        applier()
            .apply(
                listOf(base, covered, uncovered),
                CYCLE_NOW,
                listedKinds = mapOf("base-old" to BASE),
            )

    assertEquals(ApplyResult.Applied(2, 0, 0), result)
    assertEquals(listOf("base-1", "chg-2"), audited.downloaded)
    assertEquals(setOf("movimiento:mov-a", "movimiento:mov-b"), fixture.stamps().keys)
    assertEquals(
        mapOf(
            "base-1" to BASE,
            "chg-1" to CHANGE,
            "chg-unlisted" to CHANGE,
            "base-old" to BASE,
            "chg-2" to CHANGE,
        ),
        fixture.stateStore.appliedFiles(),
    )
    assertEquals(
        setOf("chg-1", "chg-unlisted", "base-old"),
        fixture.stateStore.baseManifest("base-1"),
    )
  }

  @Test
  fun `a protection base is never in the input so it is never downloaded`() = applying {
    val old = writer.base("base-old", listOf(movimientoAggregate("mov-old", foreignStamp(1))))
    val current =
        writer.base(
            "base-new",
            listOf(movimientoAggregate("mov-new", foreignStamp(2))),
            supersedes = listOf("base-old"),
        )
    val listing =
        ListingInput(
            files = listOf(old, current),
            datasetId = CYCLE_OWNER.id,
            applied = emptySet(),
            quarantined = emptyMap(),
            knownManifests = emptyMap(),
            lastKnownBases = emptySet(),
            stagedFileId = null,
            maxFormatVersion = 1,
        )
    val ready = assertIs<ListingDecision.Ready>(analyze(listing))

    applier().apply(ready.toApply, CYCLE_NOW)

    assertEquals(listOf("base-new"), audited.downloaded)
    assertEquals(setOf("movimiento:mov-new"), fixture.stamps().keys)
  }

  @Test
  fun `a file that vanishes mid-step relists and keeps the batches already committed`() = applying {
    val first = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    val second = writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(2)))
    val third = writer.change("chg-3", movimientoAggregate("mov-c", foreignStamp(3)))
    val gone = writer.change("chg-4", movimientoAggregate("mov-d", foreignStamp(4)))
    audited.stored.remove("chg-4")

    val result =
        applier(batchBytes = BATCH_LIMIT).apply(listOf(first, second, third, gone), CYCLE_NOW)

    assertEquals(ApplyResult.Relist, result)
    assertEquals(
        setOf("movimiento:mov-a", "movimiento:mov-b", "movimiento:mov-c"),
        fixture.stamps().keys,
    )
    assertEquals(setOf("chg-1", "chg-2", "chg-3"), fixture.stateStore.appliedFiles().keys)
    assertEquals(emptyMap(), fixture.stateStore.quarantined())
  }

  @Test
  fun `a missing file relists without writing the rest of its batch`() = applying {
    val ok = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    val gone = writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(2)))
    val broken = writer.change("chg-3", movimientoAggregate("mov-c", foreignStamp(3)))
    audited.stored.remove("chg-2")
    audited.stored["chg-3"] =
        StoredFile(audited.stored.getValue("chg-1").properties, byteArrayOf(1))

    val result = applier().apply(listOf(ok, gone, broken), CYCLE_NOW)

    assertEquals(ApplyResult.Relist, result)
    assertEquals(emptySet(), fixture.stamps().keys)
    assertEquals(emptyMap(), fixture.stateStore.appliedFiles())
    assertEquals(emptyMap(), fixture.stateStore.quarantined())
  }

  @Test
  fun `an unreadable change is quarantined with one event and the rest applies`() = applying {
    val good = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    val bad = writer.change("secret-file-id", movimientoAggregate("mov-b", foreignStamp(2)))
    audited.stored["secret-file-id"] =
        StoredFile(audited.stored.getValue("secret-file-id").properties, byteArrayOf(1, 2, 3))

    val result = applier().apply(listOf(good, bad), CYCLE_NOW)

    assertEquals(ApplyResult.Applied(1, 0, 1), result)
    assertEquals(setOf("movimiento:mov-a"), fixture.stamps().keys)
    assertEquals(
        mapOf("secret-file-id" to QuarantineReason.DigestMismatch),
        fixture.stateStore.quarantined(),
    )
    assertEquals(1, telemetry.events.size)
    val event = telemetry.events.single()
    assertEquals(SyncEventKey.FILE_UNREADABLE, event.key)
    assertEquals(SyncReasonCode.DIGEST_MISMATCH, event.reason)
    assertEquals(SyncStep.APPLY, event.step)
    assertEquals(mapOf(SyncCountKey.QUARANTINED to 1), event.counts)
  }

  @Test
  fun `an unreadable current base quarantines and pauses with a choice`() = applying {
    val base = writer.base("base-1", listOf(movimientoAggregate("mov-a", foreignStamp(1))))
    audited.stored["base-1"] =
        StoredFile(audited.stored.getValue("base-1").properties, byteArrayOf(9))

    val result = applier().apply(listOf(base), CYCLE_NOW)

    assertEquals(ApplyResult.Paused(SyncPause.ChoiceRequired, "UnreadableBase"), result)
    assertEquals(
        mapOf("base-1" to QuarantineReason.DigestMismatch),
        fixture.stateStore.quarantined(),
    )
    assertEquals(emptySet(), fixture.stamps().keys)
  }

  @Test
  fun `a current base of another owner pauses as other owner`() = applying {
    val foreign = ForeignWriter(audited, ownerSubject = "someone-else")
    val base = foreign.base("base-1", listOf(movimientoAggregate("mov-a", foreignStamp(1))))

    val result = applier().apply(listOf(base), CYCLE_NOW)

    assertEquals(ApplyResult.Paused(SyncPause.ChoiceRequired, ChoiceReason.OtherOwner.name), result)
    assertEquals(mapOf("base-1" to QuarantineReason.WrongOwner), fixture.stateStore.quarantined())
  }

  @Test
  fun `a file of a newer format pauses for an update and reports it`() = applying {
    val first = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(2)))
    val stored = audited.stored.getValue("chg-2")
    val bumped =
        deflate(inflate(stored.bytes).replaceFirst("\"formatVersion\":1", "\"formatVersion\":2"))
    audited.stored["chg-2"] =
        StoredFile(stored.properties.copy(sha256 = sha256Digest().updateAll(bumped).hex()), bumped)
    val listed = audited.describe("chg-2", audited.stored.getValue("chg-2"))

    val result = applier().apply(listOf(first, listed), CYCLE_NOW)

    assertEquals(ApplyResult.Paused(SyncPause.UpdateRequired, null), result)
    assertEquals(listOf(SyncEventKey.NEWER_FORMAT), telemetry.events.map { it.key })
    assertEquals(SyncStep.APPLY, telemetry.events.single().step)
    assertEquals(emptyMap(), fixture.stateStore.quarantined())
  }

  @Test
  fun `a change above the bound is quarantined as a future stamp and the clock stays`() = applying {
    val above = StampBound.limit(CYCLE_NOW).toEpochMilliseconds() + 1.minutes.inWholeMilliseconds
    val stamp = ChangeStamp.of(above, 0, FOREIGN_NODE).value
    val far = writer.change("chg-far", movimientoAggregate("mov-far", stamp))
    val good = writer.change("chg-ok", movimientoAggregate("mov-ok", foreignStamp(1)))
    val before = clock.next()

    val result = applier().apply(listOf(far, good), CYCLE_NOW)

    assertEquals(ApplyResult.Applied(1, 0, 1), result)
    assertEquals(mapOf("chg-far" to QuarantineReason.FutureStamp), fixture.stateStore.quarantined())
    assertEquals(mapOf("chg-far" to above), fixture.stateStore.quarantinedStamps())
    assertEquals(setOf("movimiento:mov-ok"), fixture.stamps().keys)
    assertTrue(clock.next().epochMillis < above)
    assertTrue(clock.next() > before)
    assertEquals(SyncReasonCode.FUTURE_STAMP, telemetry.events.single().reason)
  }

  @Test
  fun `a future-stamped base is quarantined without a pause and the other files apply`() =
      applying {
        val above =
            StampBound.limit(CYCLE_NOW).toEpochMilliseconds() + 1.minutes.inWholeMilliseconds
        val stamp = ChangeStamp.of(above, 0, FOREIGN_NODE).value
        val base = writer.base("base-far", listOf(movimientoAggregate("mov-far", stamp)))
        val change = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))

        val result = applier().apply(listOf(base, change), CYCLE_NOW)

        assertEquals(ApplyResult.Applied(1, 0, 1), result)
        assertEquals(
            mapOf("base-far" to QuarantineReason.FutureStamp),
            fixture.stateStore.quarantined(),
        )
        assertEquals(setOf("movimiento:mov-a"), fixture.stamps().keys)
      }

  @Test
  fun `a change just inside the bound applies`() = applying {
    val limit = StampBound.limit(CYCLE_NOW).toEpochMilliseconds()
    val file =
        writer.change(
            "chg-1",
            movimientoAggregate("mov-a", ChangeStamp.of(limit, 0, FOREIGN_NODE).value),
        )

    assertEquals(ApplyResult.Applied(1, 0, 0), applier().apply(listOf(file), CYCLE_NOW))
    assertEquals(emptyMap(), fixture.stateStore.quarantined())
  }

  @Test
  fun `three batches run the repairs once in the last commit and keep the higher budget`() =
      applying {
        val first =
            writer.change(
                "chg-1",
                movimientoAggregate("mov-a", foreignStamp(1)),
                presupuestoAggregate("pre-low", foreignStamp(2)),
            )
        val second = writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(3)))
        val third =
            writer.change(
                "chg-3",
                movimientoAggregate("mov-c", foreignStamp(4)),
                presupuestoAggregate("pre-high", foreignStamp(9)),
            )

        val result =
            applier(batchBytes = BATCH_LIMIT).apply(listOf(first, second, third), CYCLE_NOW)

        assertEquals(ApplyResult.Applied(3, 1, 0), result)
        assertEquals(1, repairCalls)
        assertEquals(listOf(2), repairsAfterCommits)
        assertEquals(null, presupuesto("pre-high").deletedAt)
        assertTrue(presupuesto("pre-low").deletedAt != null)
        assertEquals(setOf(AggregateKey("presupuesto", "pre-low")), fixture.outbox())
      }

  @Test
  fun `repairs run when only an earlier batch wrote`() = applying {
    val first =
        writer.change(
            "chg-1",
            presupuestoAggregate("pre-a", foreignStamp(2)),
            presupuestoAggregate("pre-b", foreignStamp(3)),
        )
    val bad = writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(3)))
    audited.stored["chg-2"] =
        StoredFile(audited.stored.getValue("chg-2").properties, byteArrayOf(1))

    val result = applier(batchBytes = BATCH_LIMIT).apply(listOf(first, bad), CYCLE_NOW)

    assertEquals(ApplyResult.Applied(1, 1, 1), result)
    assertEquals(1, repairCalls)
    assertTrue(presupuesto("pre-a").deletedAt != null)
  }

  @Test
  fun `a last base that covers every change still repairs in its own commit`() = applying {
    val change = writer.change("chg-1", presupuestoAggregate("pre-a", foreignStamp(2)))
    val base =
        writer.base(
            "base-1",
            listOf(
                presupuestoAggregate("pre-a", foreignStamp(2)),
                presupuestoAggregate("pre-b", foreignStamp(3)),
            ),
            manifest = listOf("chg-1"),
        )

    val result = applier().apply(listOf(base, change), CYCLE_NOW)

    assertEquals(ApplyResult.Applied(1, 1, 0), result)
    assertEquals(listOf(0), repairsAfterCommits)
    assertEquals(listOf("base-1"), audited.downloaded)
  }

  @Test
  fun `a local write during a suspended download stays dirty`() = applying {
    val file = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    remote.beforeDownload = {
      fixture.write(movimientoAggregate("mov-local", ownStamp(7), descripcion = "mine"))
    }

    applier().apply(listOf(file), CYCLE_NOW)

    assertEquals(setOf(AggregateKey("movimiento", "mov-local")), fixture.outbox())
    val capture = checkNotNull(runBlockingOutcome { fixture.store.captureChanges() })
    assertEquals(listOf("mov-local"), capture.aggregates.map { it.key.id })
    assertEquals(setOf("movimiento:mov-a", "movimiento:mov-local"), fixture.stamps().keys)
  }

  @Test
  fun `a kill after the fetch leaves nothing applied and a kill after the commit leaves it applied`() =
      applying {
        val file = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))

        atCheckpoint = { if (it == SyncCheckpoint.AfterApplyFetch) throw Killed() }
        assertFailsWith<Killed> { applier().apply(listOf(file), CYCLE_NOW) }
        assertEquals(emptySet(), fixture.stamps().keys)
        assertEquals(emptyMap(), fixture.stateStore.appliedFiles())

        atCheckpoint = { if (it == SyncCheckpoint.AfterApply) throw Killed() }
        assertFailsWith<Killed> { applier().apply(listOf(file), CYCLE_NOW) }
        assertEquals(setOf("movimiento:mov-a"), fixture.stamps().keys)
        assertEquals(mapOf("chg-1" to CHANGE), fixture.stateStore.appliedFiles())

        atCheckpoint = {}
        assertEquals(ApplyResult.Applied(1, 0, 0), applier().apply(listOf(file), CYCLE_NOW))
      }

  @Test
  fun `a drive failure is returned untouched and nothing is written`() = applying {
    val file = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    remote.failing["chg-1"] = GoogleApiError.Network

    val result = assertIs<ApplyResult.DriveFailure>(applier().apply(listOf(file), CYCLE_NOW))

    val completed = assertIs<DriveCall.Completed<*>>(result.call).result
    assertEquals(GoogleApiError.Network, assertIs<GoogleApiResult.Failure>(completed).error)
    assertEquals(emptyMap(), fixture.stateStore.appliedFiles())
  }

  @Test
  fun `a failing repair is a local failure reported without content`() = applying {
    val file = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    repairsOverride = { _, _ -> error("secret repair failure") }

    val result = applier().apply(listOf(file), CYCLE_NOW)

    assertEquals(ApplyResult.LocalFailure, result)
    assertEquals(listOf(DataOperation.SYNC_APPLY), failures.operations)
    assertEquals(emptySet(), fixture.stamps().keys)
    assertEquals(emptyMap(), fixture.stateStore.appliedFiles())
    assertEquals(emptyList(), telemetry.events)
  }

  @Test
  fun `a stamp past the bound is a merge invariant and a local failure`() = applying {
    val file = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    val refusing =
        object : ChangeClock by clock {
          override fun observe(stamp: ChangeStamp, bound: kotlin.time.Instant) = false
        }

    val result = applier(clock = refusing).apply(listOf(file), CYCLE_NOW)

    assertEquals(ApplyResult.LocalFailure, result)
    assertEquals(listOf(SyncEventKey.MERGE_INVARIANT), telemetry.events.map { it.key })
    assertEquals(SyncStep.APPLY, telemetry.events.single().step)
    assertEquals(emptyList(), failures.operations)
    assertEquals(emptySet(), fixture.stamps().keys)
  }

  @Test
  fun `an oversized change is quarantined as too large without a download and the rest applies`() =
      applying {
        val good = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
        val big =
            writer
                .change("chg-big", movimientoAggregate("mov-b", foreignStamp(2)))
                .copy(size = OVER_CAP)

        val result = applier().apply(listOf(big, good), CYCLE_NOW)

        assertEquals(ApplyResult.Applied(1, 0, 1), result)
        assertEquals(listOf("chg-1"), audited.downloaded)
        assertEquals(
            mapOf("chg-big" to QuarantineReason.TooLarge),
            fixture.stateStore.quarantined(),
        )
        assertEquals(setOf("movimiento:mov-a"), fixture.stamps().keys)
        val event = telemetry.events.single()
        assertEquals(SyncEventKey.FILE_UNREADABLE, event.key)
        assertEquals(SyncReasonCode.TOO_LARGE, event.reason)
        assertEquals(SyncStep.APPLY, event.step)
        assertEquals(mapOf(SyncCountKey.QUARANTINED to 1), event.counts)
      }

  @Test
  fun `a file exactly at the cap is downloaded`() = applying {
    val file =
        writer
            .change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
            .copy(size = SyncCodec.DEFAULT_MAX_BYTES)

    assertEquals(ApplyResult.Applied(1, 0, 0), applier().apply(listOf(file), CYCLE_NOW))
    assertEquals(listOf("chg-1"), audited.downloaded)
  }

  @Test
  fun `an oversized current base is quarantined as too large and pauses without a download`() =
      applying {
        val base =
            writer
                .base("base-big", listOf(movimientoAggregate("mov-a", foreignStamp(1))))
                .copy(size = OVER_CAP)
        val change = writer.change("chg-1", movimientoAggregate("mov-b", foreignStamp(2)))

        val result = applier().apply(listOf(base, change), CYCLE_NOW)

        assertEquals(ApplyResult.Paused(SyncPause.ChoiceRequired, "UnreadableBase"), result)
        assertEquals(emptyList(), audited.downloaded)
        assertEquals(
            mapOf("base-big" to QuarantineReason.TooLarge),
            fixture.stateStore.quarantined(),
        )
        assertEquals(emptySet(), fixture.stamps().keys)
      }

  @Test
  fun `a second apply over the same listing downloads neither oversized file and agrees`() =
      applying {
        val base =
            writer
                .base("base-big", listOf(movimientoAggregate("mov-a", foreignStamp(1))))
                .copy(size = OVER_CAP)
        val change =
            writer
                .change("chg-big", movimientoAggregate("mov-b", foreignStamp(2)))
                .copy(size = OVER_CAP)

        val firstChange = applier().apply(listOf(change), CYCLE_NOW)
        val firstBase = applier().apply(listOf(base, change), CYCLE_NOW)
        val secondChange = applier().apply(listOf(change), CYCLE_NOW)
        val secondBase = applier().apply(listOf(base, change), CYCLE_NOW)

        assertEquals(ApplyResult.Applied(0, 0, 1), firstChange)
        assertEquals(firstChange, secondChange)
        assertEquals(ApplyResult.Paused(SyncPause.ChoiceRequired, "UnreadableBase"), firstBase)
        assertEquals(firstBase, secondBase)
        assertEquals(emptyList(), audited.downloaded)
        assertEquals(
            mapOf("base-big" to QuarantineReason.TooLarge, "chg-big" to QuarantineReason.TooLarge),
            fixture.stateStore.quarantined(),
        )
      }

  @Test
  fun `an oversized file is never deleted`() = applying {
    val base =
        writer
            .base("base-big", listOf(movimientoAggregate("mov-a", foreignStamp(1))))
            .copy(size = OVER_CAP)
    val change =
        writer
            .change("chg-big", movimientoAggregate("mov-b", foreignStamp(2)))
            .copy(size = OVER_CAP)

    applier().apply(listOf(change), CYCLE_NOW)
    applier().apply(listOf(base), CYCLE_NOW)

    assertEquals(emptyList(), audited.downloaded)
    assertEquals(0, audited.count("delete"))
    assertEquals(emptyList(), audited.deleted)
    assertEquals(setOf("base-big", "chg-big"), audited.stored.keys)
  }

  @Test
  fun `a file without a listed size whose download overruns is quarantined as too large`() =
      applying {
        val good = writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
        val unsized =
            writer
                .change("chg-big", movimientoAggregate("mov-b", foreignStamp(2)))
                .copy(size = null)
        remote.failing["chg-big"] = GoogleApiError.InvalidResponse

        val result = applier().apply(listOf(good, unsized), CYCLE_NOW)

        assertEquals(ApplyResult.Applied(1, 0, 1), result)
        assertEquals(listOf("chg-1", "chg-big"), audited.downloaded)
        assertEquals(
            mapOf("chg-big" to QuarantineReason.TooLarge),
            fixture.stateStore.quarantined(),
        )
        assertEquals(SyncReasonCode.TOO_LARGE, telemetry.events.single().reason)
      }

  @Test
  fun `nothing reported carries a file ID, a node or row content`() = applying {
    val good =
        writer.change(
            "secret-file-1",
            movimientoAggregate("mov-a", foreignStamp(1), descripcion = SECRET),
        )
    val bad =
        writer.change(
            "secret-file-2",
            movimientoAggregate("mov-b", foreignStamp(2), descripcion = SECRET),
        )
    audited.stored["secret-file-2"] =
        StoredFile(audited.stored.getValue("secret-file-2").properties, byteArrayOf(5))
    val big =
        writer
            .change("secret-file-3", movimientoAggregate("mov-c", foreignStamp(3)))
            .copy(size = OVER_CAP)
    repairsOverride = { _, _ -> error(SECRET) }

    applier().apply(listOf(good, bad, big), CYCLE_NOW)

    val visible = telemetry.text() + failures.operations
    assertFalse("secret" in visible, visible)
    assertFalse(FOREIGN_NODE in visible, visible)
    assertFalse("mov-" in visible, visible)
  }

  @Test
  fun `the batches hold at most the limit of stored bytes and a file never splits`() = applying {
    val files =
        (1..5).map { writer.change("chg-$it", movimientoAggregate("mov-$it", foreignStamp(it))) }
    val sizes = files.map { it.copy(size = if (it.fileId == "chg-3") 14L else 5L) }

    applier(batchBytes = BATCH_LIMIT).apply(sizes, CYCLE_NOW)

    assertEquals(
        listOf(
            "dl:chg-1",
            "dl:chg-2",
            "commit",
            "dl:chg-3",
            "commit",
            "dl:chg-4",
            "dl:chg-5",
            "commit",
        ),
        trace,
    )
  }

  @Test
  fun `a batch of highly compressible changes is split by decoded size, repairing once at the end`() =
      applying {
        val padding = "a".repeat(DECODED_PADDING)
        val files =
            (1..4).map {
              writer.change(
                  "chg-$it",
                  movimientoAggregate("mov-$it", foreignStamp(it), descripcion = padding),
              )
            }
        assertTrue(files.all { checkNotNull(it.size) < DECODED_PADDING / 10 })

        val result = applier(batchDecodedBytes = DECODED_LIMIT).apply(files, CYCLE_NOW)

        assertEquals(ApplyResult.Applied(4, 0, 0), result)
        assertEquals(
            listOf("dl:chg-1", "dl:chg-2", "commit", "dl:chg-3", "dl:chg-4", "commit"),
            trace,
        )
        assertEquals(1, repairCalls)
        assertEquals(listOf(1), repairsAfterCommits)
        assertEquals(
            files.map { it.fileId }.toSet(),
            fixture.stateStore.appliedFiles().keys,
        )
      }

  @Test
  fun `a file over the decoded cap still commits, alone`() = applying {
    val padding = "a".repeat(DECODED_PADDING)
    val files =
        (1..2).map {
          writer.change(
              "chg-$it",
              movimientoAggregate("mov-$it", foreignStamp(it), descripcion = padding),
          )
        }

    val result = applier(batchDecodedBytes = 1).apply(files, CYCLE_NOW)

    assertEquals(ApplyResult.Applied(2, 0, 0), result)
    assertEquals(listOf("dl:chg-1", "commit", "dl:chg-2", "commit"), trace)
    assertEquals(listOf(1), repairsAfterCommits)
  }

  private fun applying(block: suspend ApplierScope.() -> Unit) = withLocalStore { fixture ->
    fixture.stateStore.create(CYCLE_OWNER.subject, AssociationState.Ready)
    val scope = ApplierScope(fixture)
    scope.clock.prepare { DataOutcome.Success(fixture.maxStamp()) }
    scope.block()
  }

  private fun <T> runBlockingOutcome(block: suspend () -> DataOutcome<T>): T =
      when (val outcome = runBlocking { block() }) {
        is DataOutcome.Success -> outcome.data
        is DataOutcome.Failure -> throw AssertionError("Expected success", outcome.error)
      }

  private class Killed : RuntimeException()
}

private object ApplierNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private fun presupuestoAggregate(id: String, stamp: String): SyncAggregate =
    SyncAggregate.of(
        PresupuestoRow(
            id = id,
            categoriaId = "cat-a",
            moneda = "COP",
            montoMinor = 50_000,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = null,
        )
    )

/** Every download is recorded and can be held, failed or answered by the scope's script. */
private class ApplierRemote(private val audited: AuditedRemote) : SyncRemote by audited {
  var beforeDownload: suspend (String) -> Unit = {}
  val failing = mutableMapOf<String, GoogleApiError>()
  val trace = mutableListOf<String>()

  override suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray> {
    trace += "dl:$id"
    beforeDownload(id)
    failing[id]?.let {
      audited.downloaded += id
      return GoogleApiResult.Failure(it)
    }
    return audited.download(grant, id, maxBytes)
  }
}

private class ApplierFailures : DataFailureReporter {
  val operations = mutableListOf<DataOperation>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    operations += operation
  }
}

private class ApplierScope(val fixture: SyncLocalStoreFixture) {
  val audited = AuditedRemote()
  val remote = ApplierRemote(audited)
  val writer = ForeignWriter(audited)
  val telemetry = RecordingSyncTelemetry()
  val failures = ApplierFailures()
  val wall = WallClock()
  val clock: ChangeClock = HybridChangeClock(wall, ApplierNode)
  var atCheckpoint: suspend (SyncCheckpoint) -> Unit = {}
  var repairsOverride: ((TallybookDatabase, ChangeClock) -> Int)? = null
  var repairCalls = 0
  private var commits = 0
  val repairsAfterCommits = mutableListOf<Int>()
  val trace: MutableList<String>
    get() = remote.trace

  private val tokens =
      VerifiedDriveTokens(
          FakeDriveClient(),
          FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT)),
          GoogleApiTransport(
              createGoogleHttpClient(
                  MockEngine {
                    respond(
                        """{"sub":"${CYCLE_OWNER.subject}"}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                  }
              )
          ),
      )

  fun applier(
      batchBytes: Long = 12L * 1024 * 1024,
      batchDecodedBytes: Long = 16L * 1024 * 1024,
      clock: ChangeClock = this.clock,
  ): SyncApplier {
    val drive = OwnerDrive(CYCLE_OWNER, tokens, remote, pause = {})
    return SyncApplier(
        fetcher = SyncFileFetcher(drive, SyncCodec()),
        localStore = fixture.store,
        stateStore = fixture.stateStore,
        clock = clock,
        checkpoints =
            SyncCheckpoints {
              if (it == SyncCheckpoint.AfterApply) {
                commits++
                trace += "commit"
              }
              atCheckpoint(it)
            },
        telemetry = telemetry,
        failures = failures,
        repairs = { database, repairClock ->
          repairCalls++
          repairsAfterCommits += commits
          repairsOverride?.invoke(database, repairClock) ?: SyncRepairs.run(database, repairClock)
        },
        batchBytes = batchBytes,
        batchDecodedBytes = batchDecodedBytes,
    )
  }

  fun presupuesto(id: String): PresupuestoRow =
      fixture.database.selectRawByIds(SyncTables.Presupuesto, listOf(id)).single() as PresupuestoRow
}
