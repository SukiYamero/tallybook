package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.sync.CYCLE_NOW
import com.kurobello.tallybook.core.data.sync.CYCLE_OWNER
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.CycleHarness
import com.kurobello.tallybook.core.data.sync.CycleMode
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncDecodeResult
import com.kurobello.tallybook.core.data.sync.SyncExpectation
import com.kurobello.tallybook.core.data.sync.cuentaAggregate
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.withCycle
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class LowThresholds : CompactionTuning {
  override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
  override val forceHashMismatch = false
}

private fun usdCuenta(id: String, stamp: String): SyncAggregate =
    SyncAggregate.of(
        CuentaRow(
            id = id,
            nombre = id,
            tipo = "EFECTIVO",
            moneda = "USD",
            saldoInicialMinor = 0,
            diaCorte = null,
            color = "emerald",
            archivada = 0,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = null,
        )
    )

private fun aheadStamp(): String =
    ChangeStamp.of((CYCLE_NOW + 5.minutes).toEpochMilliseconds(), 0, FOREIGN_NODE).value

private fun CycleHarness.envelope(id: String): SyncEnvelope {
  val file = audited.stored.getValue(id)
  val expectation = SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, file.properties.sha256)
  return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
}

/**
 * This phone holds `mov-own` and a COP `cue-own`. Drive holds the readable base `b1` (`mov-b1`, a
 * USD `cue-usd`, the latter stamped ahead of this phone's clock), an unreadable base `unreadable`
 * that lists `b1` in its `supersedes`, and the readable change `chg-1`; the cycle has paused.
 */
private suspend fun CycleHarness.pausedWithUnreadableBase() {
  fixture.write(
      movimientoAggregate("mov-own", ownStamp(1)),
      cuentaAggregate("cue-own", ownStamp(2)),
  )
  val writer = ForeignWriter(audited)
  writer.base(
      "b1",
      listOf(movimientoAggregate("mov-b1", foreignStamp(3)), usdCuenta("cue-usd", aheadStamp())),
  )
  writer.base(
      "unreadable",
      listOf(movimientoAggregate("mov-u", foreignStamp(5))),
      supersedes = listOf("b1"),
  )
  corrupt("unreadable")
  writer.change("chg-1", movimientoAggregate("mov-c1", foreignStamp(6)))
  assertEquals(SyncStatus.ChoiceRequired, run())
  assertEquals("UnreadableBase", stateStore.read()?.pauseDetail)
}

private val FOLDED_KEYS = setOf("movimiento:mov-b1", "cuenta:cue-usd", "movimiento:mov-c1")

class WholeCopyChoiceTest {

  @Test
  fun `a preview shows both copies and writes nothing`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()
    val stateBefore = h.stateStore.read()
    val quarantineBefore = h.stateStore.quarantined()
    h.audited.log.clear()

    val loaded = assertIs<ChoicePreviewResult.Loaded>(rig.choice.preview()).preview

    assertEquals(EMAIL, loaded.account)
    assertEquals(1, loaded.blocking)
    assertEquals(
        AssociationCounts(movimientos = 1, cuentas = 1, categorias = 0),
        loaded.thisPhone.counts,
    )
    assertEquals(setOf(Moneda.COP), loaded.thisPhone.currencies)
    assertNull(loaded.thisPhone.sourceDevice)
    assertEquals(h.wall.now(), loaded.thisPhone.capturedAt)
    val drive = checkNotNull(loaded.drive)
    // b1 stays current although the declined base claims it, and chg-1 is not in b1's manifest.
    assertEquals(AssociationCounts(movimientos = 2, cuentas = 1, categorias = 0), drive.counts)
    assertEquals(setOf(Moneda.USD), drive.currencies)
    assertEquals("····${FOREIGN_NODE.takeLast(4)}", drive.sourceDevice)
    assertEquals(stateBefore, h.stateStore.read())
    assertEquals(quarantineBefore, h.stateStore.quarantined())
    assertEquals(0, h.audited.count("create") + h.audited.count("delete"))
    assertEquals(emptyList(), rig.protectedFiles())
    assertEquals(0, rig.host.epochBumps)
  }

  @Test
  fun `the preview has no Drive copy when nothing is readable`() = withRig { h, rig ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited)
        .base("unreadable", listOf(movimientoAggregate("mov-u", foreignStamp(2))))
    h.corrupt("unreadable")
    assertEquals(SyncStatus.ChoiceRequired, h.run())

    val loaded = assertIs<ChoicePreviewResult.Loaded>(rig.choice.preview()).preview

    assertNull(loaded.drive)
    assertEquals(1, loaded.blocking)
  }

  @Test
  fun `a preview that cannot read Drive says so`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()

    h.audited.failOnce("list", GoogleApiError.Network)
    assertEquals(ChoicePreviewResult.Failed(retryable = true), rig.choice.preview())

    h.audited.failAlways("list", GoogleApiError.PermissionDenied)
    assertEquals(ChoicePreviewResult.Failed(retryable = false), rig.choice.preview())
    h.audited.failAlways("list", null)

    h.corrupt("chg-1")
    assertEquals(ChoicePreviewResult.DriveUnreadable, rig.choice.preview())
  }

  @Test
  fun `the previews never print the email or the device label`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()

    val text = assertIs<ChoicePreviewResult.Loaded>(rig.choice.preview()).preview.toString()

    assertFalse(EMAIL in text)
    assertFalse(FOREIGN_NODE.takeLast(4) in text)
  }

  @Test
  fun `using Drive's copy keeps the base a declined base claimed and replaces the rows`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        val before = rig.rows()

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

        assertEquals(FOLDED_KEYS, h.fixture.stamps().keys)
        val protectedFile = rig.protectedFiles().single()
        val copy = decodeProtected(protectedFile)
        assertEquals(before, copy.aggregates)
        assertEquals(SyncFileKind.Base, copy.kind)
        assertEquals(CYCLE_OWNER.id, copy.datasetId)
        assertEquals(mapOf("unreadable" to QuarantineReason.Declined), h.stateStore.quarantined())
        assertTrue("unreadable" in h.audited.stored)
        assertEquals(0, h.audited.count("create") + h.audited.count("delete"))
        val state = checkNotNull(h.stateStore.read())
        assertNull(state.pause)
        assertEquals(listOf("b1"), state.lastKnownBases)
        assertEquals(setOf("b1", "chg-1"), h.stateStore.appliedFiles().keys)
        assertEquals(emptySet(), h.fixture.outbox())
        assertEquals(1, rig.host.epochBumps)
        assertEquals(1, rig.host.cycleRequests)
        assertEquals(1, rig.reseeds)
        assertTrue(rig.clock.next() > checkNotNull(h.fixture.maxStamp()))
      }

  @Test
  fun `after using Drive's copy a cycle neither republishes the rows nor pauses again`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        rig.choice.useDriveCopy()
        h.audited.log.clear()

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(0, h.audited.count("create"))
        assertEquals(0, h.audited.count("download"))
        assertNull(h.stateStore.read()?.pause)
        assertEquals(FOLDED_KEYS, h.fixture.stamps().keys)
        assertTrue("unreadable" in h.audited.stored)
        assertEquals(emptyList(), h.audited.deleted)
      }

  @Test
  fun `a declined unreadable entry listed by ID leaves the base it never claimed current`() =
      withRig { h, rig ->
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        ForeignWriter(h.audited).base("b1", listOf(movimientoAggregate("mov-b1", foreignStamp(3))))
        h.audited.listedOnly += SyncFile.Unreadable("bad-props", "invalid:node", SyncFileKind.Base)
        assertEquals(SyncStatus.ChoiceRequired, h.run())

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

        assertEquals(setOf("movimiento:mov-b1"), h.fixture.stamps().keys)
        assertEquals(mapOf("bad-props" to QuarantineReason.Declined), h.stateStore.quarantined())
        assertIs<SyncStatus.UpToDate>(h.run())
        assertNull(h.stateStore.read()?.pause)
        assertIs<ListingDecision.Ready>(h.decision())
      }

  @Test
  fun `using Drive's copy with no readable base folds the changes alone and publishes a base`() =
      withRig { h, rig ->
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        val writer = ForeignWriter(h.audited, ownerSubject = "someone-else")
        writer.base("other-owner", listOf(movimientoAggregate("mov-x", foreignStamp(2))))
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-c1", foreignStamp(3)))
        assertEquals(SyncStatus.ChoiceRequired, h.run())
        assertEquals("OtherOwner", h.stateStore.read()?.pauseDetail)

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

        assertEquals(setOf("movimiento:mov-c1"), h.fixture.stamps().keys)
        assertEquals(emptyList(), checkNotNull(h.stateStore.read()).lastKnownBases)
        assertIs<SyncStatus.UpToDate>(h.run())
        val created = h.audited.createdLog.single()
        assertEquals(SyncFileKind.Base, created.second)
        assertEquals(listOf("chg-1"), checkNotNull(h.envelope(created.first).base).manifest)
        assertTrue("other-owner" in h.audited.stored)
        assertEquals(emptyList(), h.audited.deleted)
      }

  @Test
  fun `using Drive's copy with nothing readable refuses and changes nothing`() = withRig { h, rig ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited)
        .base("unreadable", listOf(movimientoAggregate("mov-u", foreignStamp(2))))
    h.corrupt("unreadable")
    assertEquals(SyncStatus.ChoiceRequired, h.run())
    val before = rig.rows()

    assertEquals(ChoiceResult.DriveUnreadable, rig.choice.useDriveCopy())

    assertEquals(before, rig.rows())
    assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
    assertEquals(emptyList(), rig.protectedFiles())
    assertEquals(mapOf("unreadable" to QuarantineReason.DigestMismatch), h.stateStore.quarantined())
  }

  @Test
  fun `a marker that names the dataset leaves nothing to use, keeps no copy and changes no row`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        val before = rig.rows()
        h.audited.markers["marker-1"] =
            SyncFile.EraseMarker(
                "marker-1",
                setOf(CYCLE_OWNER.id),
                Instant.fromEpochMilliseconds(5),
                null,
            )

        val preview = assertIs<ChoicePreviewResult.Loaded>(rig.choice.preview()).preview
        assertNull(preview.drive)
        assertEquals(0, preview.blocking)
        assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.keepThisPhone())
        assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.useDriveCopy())

        assertEquals(before, rig.rows())
        assertEquals(emptyList(), rig.protectedFiles())
        assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
        assertEquals(emptyList(), h.audited.deleted)
      }

  @Test
  fun `a readable file that fails to fetch fails the action and changes nothing`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        val before = rig.rows()
        val quarantine = h.stateStore.quarantined()
        h.corrupt("chg-1")

        assertEquals(ChoiceResult.DriveUnreadable, rig.choice.useDriveCopy())

        assertEquals(before, rig.rows())
        assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
        assertEquals(quarantine, h.stateStore.quarantined())
        assertEquals(emptyList(), rig.protectedFiles())
        assertEquals(0, rig.host.epochBumps)
      }

  @Test
  fun `a file that vanished from Drive since the listing fails the action as retryable`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        h.audited.staleListed += h.audited.describe("chg-1", h.audited.stored.getValue("chg-1"))
        h.audited.stored.remove("chg-1")

        assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.useDriveCopy())

        assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
        assertEquals(emptyList(), rig.protectedFiles())
      }

  @Test
  fun `without Google's time nothing is replaced`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()
    h.audited.serverTime = null

    assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.useDriveCopy())
    assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.keepThisPhone())

    assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
  }

  @Test
  fun `a copy that does not encode returns CannotProtect and changes nothing`() =
      withRig(SyncCodec(maxBytes = 10)) { h, rig ->
        h.pausedWithUnreadableBase()
        val before = rig.rows()
        val state = h.stateStore.read()

        assertEquals(ChoiceResult.CannotProtect, rig.choice.useDriveCopy())

        assertEquals(before, rig.rows())
        assertEquals(state, h.stateStore.read())
        assertEquals(
            mapOf("unreadable" to QuarantineReason.DigestMismatch),
            h.stateStore.quarantined(),
        )
        assertEquals(emptyList(), rig.protectedFiles())
        assertEquals(0, rig.host.epochBumps)
      }

  @Test
  fun `a failing write returns CannotProtect and changes nothing`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()
    val before = rig.rows()
    val state = h.stateStore.read()
    rig.directory.writeText("not a folder")

    assertEquals(ChoiceResult.CannotProtect, rig.choice.useDriveCopy())

    assertEquals(before, rig.rows())
    assertEquals(state, h.stateStore.read())
    assertEquals(mapOf("unreadable" to QuarantineReason.DigestMismatch), h.stateStore.quarantined())
    assertEquals(0, rig.host.epochBumps)
    assertEquals(listOf(DataOperation.SYNC_CHOICE), rig.failures.reported.map { it.first })
    val text = rig.failures.reported.joinToString { "${it.second} ${it.second.message}" }
    listOf(CYCLE_OWNER.subject, EMAIL, FOREIGN_NODE, OWN_NODE, "unreadable", "b1", "chg-1")
        .forEach { assertFalse(it in text, "the report carries $it") }
  }

  @Test
  fun `a kill between the protected write and the replacement leaves the pause and the rows`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        val before = rig.rows()
        rig.store.afterSave = { throw IllegalStateException("killed") }

        assertFailsWith<IllegalStateException> { rig.choice.useDriveCopy() }

        assertEquals(before, rig.rows())
        assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
        assertEquals(
            mapOf("unreadable" to QuarantineReason.DigestMismatch),
            h.stateStore.quarantined(),
        )
        assertEquals(1, rig.protectedFiles().size)
        rig.store.afterSave = {}

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())
        assertEquals(FOLDED_KEYS, h.fixture.stamps().keys)
      }

  @Test
  fun `a row written after the copy was taken is protected by a retry, never lost`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()
        rig.store.afterSave = { h.fixture.write(movimientoAggregate("mov-late", ownStamp(9))) }

        assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.useDriveCopy())

        assertTrue("movimiento:mov-late" in h.fixture.stamps())
        assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
        rig.store.afterSave = {}

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

        val keys = decodeProtected(rig.protectedFiles().single()).aggregates.map { it.key.id }
        assertTrue("mov-late" in keys)
        assertEquals(FOLDED_KEYS, h.fixture.stamps().keys)
      }

  @Test
  fun `the saved name carries the owner tag of the subject and no log carries an identifier`() =
      withRig { h, rig ->
        h.pausedWithUnreadableBase()

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

        val name = rig.protectedFiles().single().name
        val listed = assertIs<DataOutcome.Success<List<ProtectedCopy>>>(rig.store.list()).data
        val owned = assertIs<ProtectedCopy.Owned>(listed.single())
        assertEquals(ProtectedCopyName.ownerTag(CYCLE_OWNER.subject), owned.ownerTag)
        assertEquals(CYCLE_OWNER.id, owned.datasetId)
        assertEquals(h.wall.now().toEpochMilliseconds() / 1000, owned.timestamp.epochSeconds)
        assertFalse(CYCLE_OWNER.subject in name)
        val text = h.telemetry.text() + rig.failures.reported.toString()
        listOf(CYCLE_OWNER.subject, EMAIL, FOREIGN_NODE, OWN_NODE).forEach {
          assertFalse(it in text, "a report carries $it")
        }
      }

  @Test
  fun `keeping this phone declines the unreadable base and the next cycle publishes a first base`() =
      withRig { h, rig ->
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        val writer = ForeignWriter(h.audited)
        writer.base("unreadable", listOf(movimientoAggregate("mov-u", foreignStamp(2))))
        writer.change("chg-1", movimientoAggregate("mov-c1", foreignStamp(3)))
        h.corrupt("unreadable")
        assertEquals(SyncStatus.ChoiceRequired, h.run())
        val before = rig.rows()

        assertEquals(ChoiceResult.Done, rig.choice.keepThisPhone())

        assertEquals(before, rig.rows())
        assertNull(h.stateStore.read()?.pause)
        assertEquals(mapOf("unreadable" to QuarantineReason.Declined), h.stateStore.quarantined())
        assertEquals(0, rig.host.epochBumps)
        assertEquals(1, rig.host.cycleRequests)
        assertEquals(emptyList(), rig.protectedFiles())

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        val created = h.audited.createdLog.single()
        assertEquals(SyncFileKind.Base, created.second)
        val base = h.envelope(created.first)
        assertEquals(listOf("chg-1"), checkNotNull(base.base).manifest)
        assertEquals(
            setOf("mov-own", "mov-c1"),
            base.aggregates.map { it.key.id }.toSet(),
        )
        assertTrue("unreadable" in h.audited.stored)
        assertEquals(emptyList(), h.audited.deleted)
      }

  @Test
  fun `a declined file never blocks a compaction and is never deleted`() = withRig { h, rig ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    val writer = ForeignWriter(h.audited)
    writer.base("unreadable", listOf(movimientoAggregate("mov-u", foreignStamp(2))))
    writer.change("chg-1", movimientoAggregate("mov-c1", foreignStamp(3)))
    h.corrupt("unreadable")
    assertEquals(SyncStatus.ChoiceRequired, h.run())
    assertEquals(ChoiceResult.Done, rig.choice.keepThisPhone())
    assertIs<SyncStatus.UpToDate>(h.run())
    h.realCompaction = true
    h.tuning = LowThresholds()
    writer.change("chg-2", movimientoAggregate("mov-c2", foreignStamp(4)))

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertEquals(2, h.audited.createdLog.count { it.second == SyncFileKind.Base })
    assertTrue("unreadable" in h.audited.stored)
    assertFalse("unreadable" in h.audited.deleted)
    assertTrue(h.audited.deleted.isNotEmpty())
  }

  @Test
  fun `keeping this phone also resolves another owner's base`() = withRig { h, rig ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited, ownerSubject = "someone-else")
        .base("other-owner", listOf(movimientoAggregate("mov-x", foreignStamp(2))))
    assertEquals(SyncStatus.ChoiceRequired, h.run())
    assertEquals("OtherOwner", h.stateStore.read()?.pauseDetail)

    assertEquals(ChoiceResult.Done, rig.choice.keepThisPhone())

    assertEquals(mapOf("other-owner" to QuarantineReason.Declined), h.stateStore.quarantined())
    assertIs<SyncStatus.UpToDate>(h.run())
    assertEquals(SyncFileKind.Base, h.audited.createdLog.single().second)
    assertTrue("other-owner" in h.audited.stored)
    assertEquals(emptyList(), h.audited.deleted)
  }

  @Test
  fun `a declined own verified base is no longer the authority or a known base`() =
      withRig { h, rig ->
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        val own = h.audited.createdLog.single().first
        assertEquals(own, h.stateStore.read()?.verifiedBaseFileId)
        h.stateStore.pause(SyncPause.ChoiceRequired, "UnreadableBase")

        h.stateStore.declineAndResume(listOf(own))

        val state = checkNotNull(h.stateStore.read())
        assertNull(state.verifiedBaseFileId)
        assertEquals(emptyList(), state.lastKnownBases)
        assertNull(state.pause)
        assertEquals(mapOf(own to QuarantineReason.Declined), h.stateStore.quarantined())
      }

  @Test
  fun `both actions refuse without the pause`() = withRig { h, rig ->
    h.fixture.write(movimientoAggregate("mov-own", ownStamp(1)))
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-c1", foreignStamp(2)))
    val before = rig.rows()

    assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.keepThisPhone())
    assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.useDriveCopy())

    assertEquals(before, rig.rows())
    assertEquals(emptyMap(), h.stateStore.quarantined())
    assertEquals(emptyList(), rig.protectedFiles())
    assertEquals(0, rig.host.cycleRequests)
  }

  @Test
  fun `a pause that a fresh listing no longer raises is refused and stays`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()
    h.audited.stored.remove("unreadable")

    assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.keepThisPhone())
    assertEquals(ChoiceResult.Failed(retryable = true), rig.choice.useDriveCopy())

    assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
    assertEquals(
        mapOf("unreadable" to QuarantineReason.DigestMismatch),
        h.stateStore.quarantined(),
    )
  }

  @Test
  fun `a closed session is not replaced`() = withRig { h, rig ->
    h.pausedWithUnreadableBase()
    val before = rig.rows()
    rig.host.open = false

    assertEquals(ChoiceResult.Failed(retryable = false), rig.choice.useDriveCopy())

    assertEquals(before, rig.rows())
    assertEquals(SyncPause.ChoiceRequired, h.stateStore.read()?.pause)
  }

  @Test
  fun `exclusive holds the lock a cycle needs`() = withCycle { h ->
    val cycle = h.cycle()
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    coroutineScope {
      launch { cycle.exclusive { entered.complete(Unit).also { release.await() } } }
      entered.await()
      val running = launch { cycle.run(CycleMode.CheckOnly) }
      delay(150)

      assertFalse(running.isCompleted)
      assertEquals(0, h.audited.count("list"))
      release.complete(Unit)
      running.join()
      assertEquals(1, h.audited.count("list"))
    }
  }

  private fun decodeProtected(file: File): SyncEnvelope =
      assertIs<SyncDecodeResult.Decoded>(
              SyncCodec()
                  .decode(
                      file.readBytes(),
                      SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, sha256 = null),
                  )
          )
          .envelope
}
