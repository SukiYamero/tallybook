package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncTables
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val CHANGE = SyncFileKind.Change
private val BASE = SyncFileKind.Base

private class LowThresholds : CompactionTuning {
  override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
  override val forceHashMismatch = false
}

private class CompactionSpy : CompactionHook {
  val calls = mutableListOf<String>()

  override suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus {
    calls += "cleanUp"
    return SyncStatus.UpToDate(CYCLE_NOW)
  }

  override suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus {
    calls += "compact"
    return SyncStatus.UpToDate(CYCLE_NOW)
  }
}

/** The apply step of the cycle, over a file-backed dataset and files another device wrote. */
class SyncCycleApplyTest {

  @Test
  fun `a foreign change is applied once and never downloaded again`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-a", foreignStamp(2)))

    val first = h.run()

    assertIs<SyncStatus.UpToDate>(first, first.toString())
    assertEquals(listOf("chg-1"), h.audited.downloaded)
    assertEquals(setOf("movimiento:mov-a", "movimiento:mov-own"), h.fixture.stamps().keys)
    assertEquals(emptySet(), h.fixture.outbox())
    assertEquals(listOf("chg-1"), checkNotNull(h.envelope("gen-1").base).manifest)

    h.audited.log.clear()
    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(listOf("list"), h.audited.log)
    assertEquals(listOf("chg-1"), h.audited.downloaded)
  }

  @Test
  fun `a foreign base covers its changes without downloading them`() = withCycle { h ->
    val writer = ForeignWriter(h.audited)
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    writer.change("chg-1", movimientoAggregate("mov-c1", foreignStamp(2)))
    writer.change("chg-2", movimientoAggregate("mov-c2", foreignStamp(3)))
    writer.base(
        "base-f",
        listOf(
            movimientoAggregate("mov-c1", foreignStamp(2)),
            movimientoAggregate("mov-c2", foreignStamp(3)),
        ),
        manifest = listOf("chg-1", "chg-2"),
    )
    writer.change("chg-3", movimientoAggregate("mov-c3", foreignStamp(5)))

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertEquals(listOf("base-f", "chg-3"), h.audited.downloaded)
    assertEquals(
        setOf("mov-c1", "mov-c2", "mov-c3", "mov-own"),
        h.fixture.stamps().keys.map { it.removePrefix("movimiento:") }.toSet(),
    )
    assertEquals(
        mapOf(
            "base-f" to BASE,
            "chg-1" to CHANGE,
            "chg-2" to CHANGE,
            "chg-3" to CHANGE,
            "gen-1" to CHANGE,
        ),
        h.stateStore.appliedFiles(),
    )
    val decision = assertIs<ListingDecision.Ready>(h.decision())
    assertEquals(emptyList(), decision.toApply)
    assertEquals(setOf("chg-3", "gen-1"), decision.uncoveredChanges.map { it.fileId }.toSet())
    assertEquals(listOf(CHANGE), h.created())
  }

  @Test
  fun `a file deleted between the listing and its download arrives through the new base`() =
      withCycle { h ->
        val writer = ForeignWriter(h.audited)
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(2)))
        var swapped = false
        h.audited.onDownload = { id ->
          if (id == "chg-1" && !swapped) {
            swapped = true
            h.audited.stored.remove("chg-1")
            writer.base(
                "base-2",
                listOf(movimientoAggregate("mov-a", foreignStamp(2))),
                manifest = listOf("chg-1"),
            )
          }
        }

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(listOf("chg-1", "base-2"), h.audited.downloaded)
        assertEquals(listOf(RELIST_DELAY), h.applyDelays)
        assertEquals(3, h.audited.count("list"))
        assertEquals(
            mapOf("chg-1" to CHANGE, "base-2" to BASE),
            h.stateStore.appliedFiles().filterKeys { it != "gen-1" },
        )
        assertTrue("movimiento:mov-a" in h.fixture.stamps())
        assertEquals(listOf(CHANGE), h.created())
      }

  @Test
  fun `a ghost that stays listed is dropped after the third round and the cycle goes on`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        h.audited.staleListed += listedFile("ghost")

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(4, h.audited.count("list"))
        assertEquals(3, h.audited.count("download"))
        assertEquals(1, h.audited.count("metadata"))
        assertEquals(listOf(RELIST_DELAY, RELIST_DELAY), h.applyDelays)
        assertEquals(listOf(BASE), h.created())
        assertEquals(emptyList(), checkNotNull(h.envelope("gen-1").base).manifest)
      }

  @Test
  fun `a ghost does not keep a real file next to it from applying`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited).change("chg-real", movimientoAggregate("mov-a", foreignStamp(2)))
    h.audited.staleListed += listedFile("ghost")

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertTrue("movimiento:mov-a" in h.fixture.stamps())
    assertEquals(listOf("chg-real"), checkNotNull(h.envelope("gen-1").base).manifest)
  }

  @Test
  fun `an unreadable change is quarantined, the rest applies and no compaction is planned`() =
      withCycle { h ->
        val spy = CompactionSpy().also { h.compaction = it }
        h.tuning = LowThresholds()
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        val writer = ForeignWriter(h.audited)
        writer.change("chg-ok", movimientoAggregate("mov-ok", foreignStamp(2)))
        writer.change("chg-bad", movimientoAggregate("mov-bad", foreignStamp(3)))
        val good = h.audited.stored.getValue("chg-bad")
        h.audited.stored["chg-bad"] = StoredFile(good.properties, byteArrayOf(1, 2, 3))

        val status = h.run()

        assertEquals(SyncStatus.SomeFilesUnreadable(1), status)
        assertEquals(
            mapOf("chg-bad" to QuarantineReason.DigestMismatch),
            h.stateStore.quarantined(),
        )
        assertEquals(setOf("movimiento:mov-0", "movimiento:mov-ok"), h.fixture.stamps().keys)
        assertEquals(emptyList(), spy.calls)
        assertEquals(
            listOf(SyncReasonCode.DIGEST_MISMATCH),
            h.telemetry.events.filter { it.key == SyncEventKey.FILE_UNREADABLE }.map { it.reason },
        )

        val downloads = h.audited.count("download")
        assertEquals(SyncStatus.SomeFilesUnreadable(1), h.run())
        assertEquals(downloads, h.audited.count("download"))

        h.stateStore.clearQuarantine(listOf("chg-bad"))
        h.audited.stored["chg-bad"] = good
        assertIs<SyncStatus.UpToDate>(h.run())
        assertTrue("movimiento:mov-bad" in h.fixture.stamps())
        assertEquals(listOf("compact"), spy.calls)
      }

  @Test
  fun `a quarantined change an applied base covers no longer counts as unreadable`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        val writer = ForeignWriter(h.audited)
        writer.change("chg-bad", movimientoAggregate("mov-bad", foreignStamp(3)))
        val good = h.audited.stored.getValue("chg-bad")
        h.audited.stored["chg-bad"] = StoredFile(good.properties, byteArrayOf(1, 2, 3))
        assertEquals(SyncStatus.SomeFilesUnreadable(1), h.run())

        writer.base(
            "base-peer",
            listOf(movimientoAggregate("mov-bad", foreignStamp(3))),
            manifest = listOf("chg-bad"),
        )

        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(setOf("chg-bad"), h.stateStore.quarantined().keys)
        assertTrue("movimiento:mov-bad" in h.fixture.stamps())
      }

  @Test
  fun `an unreadable current base pauses for a choice with the detail and reports once`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        ForeignWriter(h.audited)
            .base("base-bad", listOf(movimientoAggregate("mov-a", foreignStamp(1))))
        h.audited.stored["base-bad"] =
            StoredFile(h.audited.stored.getValue("base-bad").properties, byteArrayOf(9))

        assertEquals(SyncStatus.ChoiceRequired, h.run())

        assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
        assertEquals("UnreadableBase", h.stateStore.read()?.pauseDetail)
        assertEquals(1, h.telemetry.events.count { it.key == SyncEventKey.FILE_UNREADABLE })
        assertEquals(0, h.audited.count("create"))
        assertEquals(SyncStatus.ChoiceRequired, h.run())
        assertEquals(1, h.telemetry.events.count { it.key == SyncEventKey.FILE_UNREADABLE })
      }

  @Test
  fun `a current base of another owner pauses for a choice as other owner`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited, ownerSubject = "someone-else")
        .base("base-other", listOf(movimientoAggregate("mov-a", foreignStamp(1))))

    assertEquals(SyncStatus.ChoiceRequired, h.run())

    assertEquals("OtherOwner", h.stateStore.read()?.pauseDetail)
    assertEquals(mapOf("base-other" to QuarantineReason.WrongOwner), h.stateStore.quarantined())
    assertEquals(0, h.audited.count("create"))
  }

  @Test
  fun `a file of a newer format pauses for an update`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-a", foreignStamp(1)))
    val stored = h.audited.stored.getValue("chg-1")
    val bumped = inflate(stored.bytes).replaceFirst("\"formatVersion\":1", "\"formatVersion\":2")
    val bytes = deflate(bumped)
    h.audited.stored["chg-1"] =
        StoredFile(stored.properties.copy(sha256 = sha256Digest().updateAll(bytes).hex()), bytes)

    assertEquals(SyncStatus.UpdateRequired, h.run())

    assertEquals(SyncPause.UpdateRequired, h.stateStore.read()?.pause)
    assertEquals(1, h.telemetry.events.count { it.key == SyncEventKey.NEWER_FORMAT })
    assertEquals(0, h.audited.count("create"))
  }

  @Test
  fun `a lone future-stamped change is released by the listing step once Google's time passes it`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        val stamp = aheadStamp(16.minutes)
        ForeignWriter(h.audited).change("chg-far", movimientoAggregate("mov-far", stamp))

        assertEquals(SyncStatus.SomeFilesUnreadable(1), h.run())

        assertEquals(mapOf("chg-far" to QuarantineReason.FutureStamp), h.stateStore.quarantined())
        assertEquals(
            mapOf("chg-far" to ChangeStamp.parse(stamp).epochMillis),
            h.stateStore.quarantinedStamps(),
        )
        assertEquals(listOf("chg-far"), h.audited.downloaded)

        moveTime(h, 30.seconds)
        assertEquals(SyncStatus.SomeFilesUnreadable(1), h.run())
        assertEquals(mapOf("chg-far" to QuarantineReason.FutureStamp), h.stateStore.quarantined())
        assertEquals(listOf("chg-far"), h.audited.downloaded)
        assertTrue("movimiento:mov-far" !in h.fixture.stamps())

        moveTime(h, 30.seconds)
        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(emptyMap(), h.stateStore.quarantined())
        assertTrue("movimiento:mov-far" in h.fixture.stamps())
      }

  @Test
  fun `a future-stamped base never pauses, the rest applies and the next cycle applies it`() =
      withCycle { h ->
        val spy = CompactionSpy().also { h.compaction = it }
        h.tuning = LowThresholds()
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        val writer = ForeignWriter(h.audited)
        writer.base("base-far", listOf(movimientoAggregate("mov-far", aheadStamp(16.minutes))))
        writer.change("chg-ok", movimientoAggregate("mov-ok", foreignStamp(2)))

        val status = h.run()

        assertEquals(SyncStatus.SomeFilesUnreadable(1), status)
        assertNull(h.stateStore.read()?.pause)
        assertEquals(mapOf("base-far" to QuarantineReason.FutureStamp), h.stateStore.quarantined())
        assertTrue("movimiento:mov-ok" in h.fixture.stamps())
        assertTrue("movimiento:mov-far" !in h.fixture.stamps())
        assertEquals(emptyList(), spy.calls)

        moveTime(h, 1.minutes)
        assertIs<SyncStatus.UpToDate>(h.run())

        assertEquals(emptyMap(), h.stateStore.quarantined())
        assertTrue("movimiento:mov-far" in h.fixture.stamps())
        assertEquals(BASE, h.stateStore.appliedFiles()["base-far"])
        assertEquals(listOf("compact"), spy.calls)
      }

  @Test
  fun `the release is skipped when the listing has no server time`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.stateStore.quarantine("chg-early", QuarantineReason.FutureStamp, 1L)
    h.audited.serverTime = null

    h.run()

    assertEquals(mapOf("chg-early" to QuarantineReason.FutureStamp), h.stateStore.quarantined())

    h.audited.serverTime = CYCLE_NOW
    h.run(CycleMode.CheckOnly)

    assertEquals(emptyMap(), h.stateStore.quarantined())
  }

  @Test
  fun `a check applies and publishes nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.fixture.write(movimientoAggregate("mov-edit", ownStamp(20)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))

    assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly))

    assertEquals(listOf("chg-1"), h.audited.downloaded)
    assertTrue("movimiento:mov-f" in h.fixture.stamps())
    assertEquals(setOf(AggregateKey("movimiento", "mov-edit")), h.fixture.outbox())
    assertEquals(listOf(BASE), h.created())
  }

  @Test
  fun `the ON_STOP flush neither applies nor uploads a first base`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))

    assertEquals(SyncStatus.Pending, h.run(CycleMode.PublishOnly))

    assertEquals(emptyList(), h.audited.downloaded)
    assertEquals(0, h.audited.count("create"))
    assertEquals(listOf("list"), h.audited.log)
  }

  @Test
  fun `the ON_STOP flush still publishes the changes of a device that has a base`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        h.fixture.write(movimientoAggregate("mov-edit", ownStamp(20)))
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))

        assertIs<SyncStatus.UpToDate>(h.run(CycleMode.PublishOnly))

        assertEquals(emptyList(), h.audited.downloaded)
        assertEquals(listOf(BASE, CHANGE), h.created())
      }

  @Test
  fun `a missing server time skips the apply and uploads no first base`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))
    h.audited.serverTime = null

    assertEquals(SyncStatus.Pending, h.run())

    assertEquals(emptyList(), h.audited.downloaded)
    assertEquals(0, h.audited.count("create"))

    h.audited.serverTime = CYCLE_NOW
    assertIs<SyncStatus.UpToDate>(h.run())
    assertEquals(listOf("chg-1"), checkNotNull(h.envelope("gen-1").base).manifest)
  }

  @Test
  fun `a missing server time still publishes the changes of a device that has a base`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        h.fixture.write(movimientoAggregate("mov-edit", ownStamp(20)))
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))
        h.audited.serverTime = null

        assertIs<SyncStatus.UpToDate>(h.run())

        assertEquals(emptyList(), h.audited.downloaded)
        assertEquals(2, h.audited.count("create"))
        assertEquals(emptySet(), h.fixture.outbox())
      }

  @Test
  fun `a local unpublished edit that loses to a foreign one publishes nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.fixture.write(movimientoAggregate("mov-a", ownStamp(10)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-a", foreignStamp(20)))

    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(1, h.audited.count("create"))
    assertEquals(foreignStamp(20), h.fixture.stamps().getValue("movimiento:mov-a"))
    assertEquals(emptySet(), h.fixture.outbox())
  }

  @Test
  fun `a repair is published by the same cycle and the compaction after it holds it`() =
      withCycle { h ->
        h.realCompaction = true
        h.tuning = LowThresholds()
        h.fixture.write(
            cuentaAggregate("cue-a", ownStamp(1)),
            cuentaAggregate("cue-b", ownStamp(4)),
            categoriaAggregate("cat-a", ownStamp(2)),
            movimientoAggregate("mov-1", ownStamp(3)),
        )
        assertIs<SyncStatus.UpToDate>(h.run())
        ForeignWriter(h.audited).change("chg-del", deletedCuenta("cue-a", foreignStamp(100)))

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertNull(h.stateStore.read()?.pause)
        val revived = h.fixture.database.selectRawByIds(SyncTables.Cuenta, listOf("cue-a")).single()
        assertNull((revived as CuentaRow).deletedAt)
        assertEquals(1L, revived.archivada)
        assertEquals(listOf(BASE, CHANGE, BASE), h.created())
        val compacted = h.envelope("gen-3")
        assertEquals(
            setOf("chg-del", "gen-1", "gen-2"),
            checkNotNull(compacted.base).manifest.toSet(),
        )
        val cuenta = compacted.aggregates.single { it.key == AggregateKey("cuenta", "cue-a") }
        assertNull(cuenta.root.deletedAt)
        assertTrue(h.telemetry.events.none { it.key == SyncEventKey.HASH_MISMATCH })
      }

  @Test
  fun `a local write during a suspended download stays dirty and publishes next`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-a", foreignStamp(5)))
        h.audited.onDownload = {
          h.audited.onDownload = {}
          h.fixture.write(movimientoAggregate("mov-a", ownStamp(30_000)))
        }

        assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly))

        assertEquals(setOf(AggregateKey("movimiento", "mov-a")), h.fixture.outbox())
        assertEquals(ownStamp(30_000), h.fixture.stamps().getValue("movimiento:mov-a"))
        assertEquals(1, h.audited.count("create"))

        assertIs<SyncStatus.UpToDate>(h.run())

        assertEquals(listOf(BASE, CHANGE), h.created())
        val published = h.envelope("gen-2").aggregates.single()
        assertEquals(ownStamp(30_000), published.root.updatedAt)
      }

  @Test
  fun `a joined device reports up to date once its change is acknowledged`() = withCycle { h ->
    ForeignWriter(h.audited).base("base-f", listOf(movimientoAggregate("mov-f", foreignStamp(1))))
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(2)))

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertEquals(listOf(CHANGE), h.created())
    assertNull(h.stateStore.read()?.verifiedBaseFileId)
    assertEquals(listOf("base-f"), h.stateStore.read()?.lastKnownBases)
    assertTrue("movimiento:mov-f" in h.fixture.stamps())
  }

  @Test
  fun `back up again after foreign files were applied names only applied files`() = withCycle { h ->
    val writer = ForeignWriter(h.audited)
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    writer.change("chg-1", movimientoAggregate("mov-f", foreignStamp(2)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.audited.stored.remove("gen-1")
    h.stateStore.forgetVerifiedBase()
    writer.change("chg-2", movimientoAggregate("mov-g", foreignStamp(3)))
    writer.change("chg-bad", movimientoAggregate("mov-bad", foreignStamp(4)))
    h.audited.stored["chg-bad"] =
        StoredFile(h.audited.stored.getValue("chg-bad").properties, byteArrayOf(7))

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    val state = checkNotNull(h.stateStore.read())
    val created = h.audited.stored.getValue(checkNotNull(state.verifiedBaseFileId))
    assertEquals(BASE, created.properties.kind)
    assertEquals(
        listOf("chg-1", "chg-2"),
        checkNotNull(h.envelope(checkNotNull(state.verifiedBaseFileId)).base).manifest,
    )
    val local = (h.fixture.store.localHash() as DataOutcome.Success).data
    assertEquals(local.hash, created.properties.contentHash)
    assertTrue("movimiento:mov-bad" !in h.fixture.stamps())
  }

  @Test
  fun `a storage failure while applying is a retryable local failure`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))
    h.repairs = { _, _ -> error("storage") }

    assertEquals(SyncStatus.Failed("local_storage", retryable = true), h.run())

    assertEquals(listOf(DataOperation.SYNC_APPLY), h.failures.operations)
    assertTrue("movimiento:mov-f" !in h.fixture.stamps())
  }

  @Test
  fun `a failed download is the Drive failure and never a pause`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-0", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-f", foreignStamp(5)))
    h.audited.failOnce("download", GoogleApiError.Network)

    assertEquals(SyncStatus.Offline, h.run())

    assertNull(h.stateStore.read()?.pause)
    assertIs<SyncStatus.UpToDate>(h.run())
    assertTrue("movimiento:mov-f" in h.fixture.stamps())
  }
}

private fun CycleHarness.created(): List<SyncFileKind> = audited.createdLog.map { it.second }

private fun aheadStamp(ahead: Duration): String =
    ChangeStamp.of((CYCLE_NOW + ahead).toEpochMilliseconds(), 0, FOREIGN_NODE).value

private fun moveTime(h: CycleHarness, by: Duration) {
  h.wall.instant += by
  h.audited.serverTime = h.wall.instant
}

private fun deletedCuenta(id: String, stamp: String): SyncAggregate =
    SyncAggregate.of(
        CuentaRow(
            id = id,
            nombre = id,
            tipo = "EFECTIVO",
            moneda = "COP",
            saldoInicialMinor = 0,
            diaCorte = null,
            color = "emerald",
            archivada = 0,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = stamp,
        )
    )

private fun CycleHarness.envelope(id: String): SyncEnvelope {
  val file = audited.stored.getValue(id)
  val expectation = SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, file.properties.sha256)
  return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
}
