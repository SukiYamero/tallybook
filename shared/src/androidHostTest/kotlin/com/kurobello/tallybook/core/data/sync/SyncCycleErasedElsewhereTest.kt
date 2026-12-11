package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereEvidence
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException

private val OWN = CYCLE_OWNER.id
private val OLD = checkNotNull(DatasetId.parse("dataset-0"))
private val HIGHER = checkNotNull(DatasetId.parse("dataset-2"))
private const val DEVICE = "Tablet"
private const val CYCLE_MARKER_ID = "marker-1"

private val LOW =
    object : CompactionTuning {
      override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
      override val forceHashMismatch = false
    }

private fun marker(named: DatasetId, id: String = CYCLE_MARKER_ID, device: String? = DEVICE) =
    SyncFile.EraseMarker(id, setOf(named), Instant.fromEpochMilliseconds(5), device)

/** The erasing device's finish: its marker is on Drive and everything it named is gone. */
private fun CycleHarness.eraseOwn() {
  audited.markers[CYCLE_MARKER_ID] = marker(OWN)
  audited.stored.clear()
}

private class ProbeCompaction : CompactionHook {
  var calls = 0

  override suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus = idle()

  override suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus = idle()

  private fun idle(): SyncStatus {
    calls++
    return SyncStatus.UpToDate(CYCLE_NOW)
  }
}

/** Runs [action] when the [n]th listing of the fake Drive starts, counted from now. */
private fun AuditedRemote.atListing(n: Int, action: () -> Unit) {
  var seen = 0
  onList = { if (++seen == n) action() }
}

private fun CycleHarness.assertNoLeak() {
  val text = telemetry.text()
  listOf(CYCLE_MARKER_ID, DEVICE, OLD.value, OWN.value, "subject-A", "gen-1").forEach {
    assertTrue(it !in text, "telemetry leaks $it: $text")
  }
}

/**
 * A marker that names the open dataset ends the cycle before anything is decided from the listing,
 * in every step that lists; every marked dataset's strays are swept.
 */
class SyncCycleErasedElsewhereTest {

  @Test
  fun `a marker naming the dataset stops every mode before anything is applied or published`() {
    CycleMode.entries.forEach { mode ->
      withCycle { h ->
        val compaction = ProbeCompaction().also { h.compaction = it }
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-2", foreignStamp(10)))
        h.audited.markers[CYCLE_MARKER_ID] = marker(OWN)

        assertEquals(SyncStatus.ErasedElsewhere, h.run(mode), "$mode")

        assertEquals(listOf(ErasedElsewhereEvidence(h.owner, setOf(OWN), DEVICE)), h.erasures)
        assertEquals(0, h.audited.count("create"), "$mode")
        assertEquals(0, h.audited.count("generateIds"), "$mode")
        assertEquals(0, h.audited.count("download"), "$mode")
        assertEquals(0, compaction.calls, "$mode")
        assertEquals(1, h.fixture.outbox().size, "$mode: nothing was captured")
        assertNull(h.stateStore.read()?.pause, "$mode")
        assertTrue(SyncBreadcrumb.ErasedElsewhere in h.telemetry.crumbs)
        h.assertNoLeak()
      }
    }
  }

  @Test
  fun `the stop comes before the clock check`() = withCycle { h ->
    h.audited.serverTime = CYCLE_NOW + 2.hours
    h.audited.markers[CYCLE_MARKER_ID] = marker(OWN)

    assertEquals(SyncStatus.ErasedElsewhere, h.run())

    assertNull(h.stateStore.read()?.pause)
  }

  @Test
  fun `datasets of lower and higher ID are not converged into or downloaded`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly += listedFile("old-base", dataset = OLD.value, kind = SyncFileKind.Base)
    h.audited.listedOnly +=
        listedFile("higher-base", dataset = HIGHER.value, kind = SyncFileKind.Base)
    h.audited.markers[CYCLE_MARKER_ID] = marker(OWN)

    assertEquals(SyncStatus.ErasedElsewhere, h.run())

    assertEquals(emptyList(), h.convergenceRequests)
    assertEquals(emptyList(), h.audited.downloaded)
    assertEquals(emptyList(), h.audited.deleted)
    assertEquals(0, h.audited.count("create"))
  }

  @Test
  fun `bases that vanish with no marker are backups missing after two cycles`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.run(CycleMode.CheckOnly)
    h.audited.stored.clear()

    assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly))
    assertEquals(SyncStatus.BackupsMissing, h.run(CycleMode.CheckOnly))
    assertTrue(h.erasures.isEmpty())
  }

  @Test
  fun `the same listing plus a marker naming the dataset is erased on the first cycle`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.run()
        h.run(CycleMode.CheckOnly)
        h.eraseOwn()

        assertEquals(SyncStatus.ErasedElsewhere, h.run(CycleMode.CheckOnly))
        assertEquals(SyncStatus.ErasedElsewhere, h.run(CycleMode.CheckOnly))

        assertNull(h.stateStore.read()?.pause)
        assertEquals(0, h.stateStore.read()?.missingStreak)
        assertEquals(2, h.erasures.size)
      }

  @Test
  fun `a corrupt marker leaves backups missing and reports itself`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.run(CycleMode.CheckOnly)
    h.audited.stored.clear()
    h.audited.listedOnly += SyncFile.UnreadableMarker("corrupt", "invalid:idCount")

    assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly))
    assertEquals(SyncStatus.BackupsMissing, h.run(CycleMode.CheckOnly))

    val reports = h.telemetry.events.filter { it.key == SyncEventKey.ERASE_MARKER_UNREADABLE }
    assertEquals(1, reports.size)
    assertEquals(SyncReasonCode.MARKER_INVALID, reports.first().reason)
    assertTrue(h.erasures.isEmpty())
  }

  @Test
  fun `a create the erase overtook is deleted by the post-upload listing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.onCreate = {
      h.audited.onCreate = {}
      h.eraseOwn()
    }

    assertEquals(SyncStatus.ErasedElsewhere, h.run())

    assertEquals(emptyMap(), h.audited.stored)
    assertEquals(setOf(CYCLE_MARKER_ID), h.audited.markers.keys)
    assertTrue("gen-1" in h.audited.deleted)
    assertEquals(listOf(ErasedElsewhereEvidence(h.owner, setOf(OWN), DEVICE)), h.erasures)
    assertNull(h.stateStore.read()?.pause)
    h.assertNoLeak()
  }

  @Test
  fun `the post-upload listing finds the file even when a lagging listing hides it`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.onCreate = {
          h.audited.onCreate = {}
          h.audited.markers[CYCLE_MARKER_ID] = marker(OWN)
        }
        h.audited.atListing(2) { h.audited.unlisted += "gen-1" }

        assertEquals(SyncStatus.ErasedElsewhere, h.run())

        assertTrue("gen-1" in h.audited.deleted, "deleted by ID")
        assertEquals(emptyMap(), h.audited.stored)
      }

  @Test
  fun `a marker found by the re-list after a missing file stops the cycle as erased elsewhere`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.staleListed += listedFile("ghost")
        h.audited.atListing(2) { h.audited.markers[CYCLE_MARKER_ID] = marker(OWN) }

        assertEquals(SyncStatus.ErasedElsewhere, h.run())

        assertEquals(2, h.audited.count("list"), "the cycle listing and the apply step's re-list")
        assertEquals(1, h.audited.count("download"), "no second attempt after the marker")
        assertEquals(0, h.audited.count("create"))
        assertEquals(listOf(ErasedElsewhereEvidence(h.owner, setOf(OWN), DEVICE)), h.erasures)
        assertEquals(1, h.fixture.outbox().size, "nothing was captured")
        h.assertNoLeak()
      }

  @Test
  fun `a marker that lands after the re-list is handled by the next cycle`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.audited.markers[CYCLE_MARKER_ID] = marker(OWN)

    assertEquals(SyncStatus.ErasedElsewhere, h.run(CycleMode.CheckOnly))

    assertEquals(emptyMap(), h.audited.stored)
    assertEquals(1, h.erasures.size)
  }

  @Test
  fun `a stray left by a killed device is removed by another device's first listing`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.onCreate = {
          h.audited.onCreate = {}
          h.eraseOwn()
        }
        h.atCheckpoint = {
          if (it == SyncCheckpoint.AfterCreate) throw CancellationException("kill")
        }
        assertFailsWith<CancellationException> { h.run() }
        assertEquals(setOf("gen-1"), h.audited.stored.keys, "the stray stays")

        withLocalStore { thirdFixture ->
          val third =
              CycleHarness(
                  thirdFixture,
                  remote = h.audited,
                  owner = Dataset.Google(checkNotNull(DatasetId.parse("dataset-3")), "subject-A"),
              )
          third.associate()

          assertNotEquals(SyncStatus.ErasedElsewhere, third.run(CycleMode.CheckOnly))
          third.run(CycleMode.CheckOnly)

          assertEquals(emptyMap(), h.audited.stored)
          val removed = third.telemetry.events.filter { it.key == SyncEventKey.ERASE_STRAY_REMOVED }
          assertEquals(1, removed.size)
          assertEquals(mapOf(SyncCountKey.FILES to 1), removed.single().counts)
          assertTrue(third.erasures.isEmpty())
          third.assertNoLeak()
        }
      }

  @Test
  fun `a sweep leaves markers, access checks and files of no dataset and removes the rest`() =
      withCycle { h ->
        h.audited.markers[CYCLE_MARKER_ID] = marker(OLD)
        h.audited.listedOnly +=
            listOf(
                SyncFile.UnreadableMarker("corrupt-marker", "invalid:ids"),
                SyncFile.Unrecognized("newer-marker", ERASE_MARKER_KIND, 2, datasetId = OLD),
                SyncFile.Unrecognized("access-check", ACCESS_CHECK_KIND, 1, datasetId = OLD),
                SyncFile.Unreadable("moneta-style", "missing:tallybookKind"),
                SyncFile.Unrecognized("orphan", "change", 9),
                SyncFile.Unreadable(
                    "bad-base",
                    "invalid:sha256",
                    SyncFileKind.Base,
                    datasetId = OLD,
                ),
                SyncFile.Unrecognized("newer-change", "change", 9, datasetId = OLD),
            )

        h.run(CycleMode.CheckOnly)

        assertEquals(setOf("bad-base", "newer-change"), h.audited.deleted.toSet())
        assertEquals(2, h.audited.deleted.size)
        assertTrue(CYCLE_MARKER_ID in h.audited.markers)
        val kept = h.audited.listedOnly.map { it.fileId }.toSet()
        assertEquals(
            setOf("corrupt-marker", "newer-marker", "access-check", "moneta-style", "orphan"),
            kept,
        )
        h.assertNoLeak()
      }

  @Test
  fun `a sweep deletes at most twenty files per cycle and bases first`() = withCycle { h ->
    h.audited.markers[CYCLE_MARKER_ID] = marker(OLD)
    (1..22).forEach { h.audited.listedOnly += listedFile("c-%02d".format(it), dataset = OLD.value) }
    (1..5).forEach {
      h.audited.listedOnly += listedFile("b-$it", dataset = OLD.value, kind = SyncFileKind.Base)
    }

    h.run(CycleMode.CheckOnly)

    assertEquals(20, h.audited.deleted.size)
    assertEquals(setOf("b-1", "b-2", "b-3", "b-4", "b-5"), h.audited.deleted.take(5).toSet())
    val first = h.telemetry.events.single { it.key == SyncEventKey.ERASE_STRAY_REMOVED }
    assertEquals(mapOf(SyncCountKey.FILES to 20), first.counts)

    h.run(CycleMode.CheckOnly)

    assertEquals(27, h.audited.deleted.size)
    assertEquals(0, h.audited.listedOnly.size)
  }

  @Test
  fun `the budget of twenty is shared by every listing of the cycle`() = withCycle { h ->
    h.audited.markers[CYCLE_MARKER_ID] = marker(OLD)
    (1..30).forEach { h.audited.listedOnly += listedFile("c-%02d".format(it), dataset = OLD.value) }
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))

    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(2, h.audited.count("list"))
    assertEquals(20, h.audited.deleted.size, "listing and re-list share one budget")
  }

  @Test
  fun `a failing delete changes nothing about the status and is tried again`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.audited.markers[CYCLE_MARKER_ID] = marker(OLD)
    h.audited.listedOnly += listedFile("stray", dataset = OLD.value)
    h.audited.failAlways("delete", GoogleApiError.PermissionDenied)

    assertIs<SyncStatus.UpToDate>(h.run(CycleMode.CheckOnly))

    assertEquals(emptyList(), h.audited.deleted)
    assertEquals(listOf("stray"), h.audited.listedOnly.map { it.fileId })
    assertTrue(h.telemetry.events.none { it.key == SyncEventKey.ERASE_STRAY_REMOVED })

    h.audited.failAlways("delete", null)
    assertIs<SyncStatus.UpToDate>(h.run(CycleMode.CheckOnly))

    assertEquals(listOf("stray"), h.audited.deleted)
  }

  @Test
  fun `a stray already gone is done and is not reported as removed`() = withCycle { h ->
    h.audited.markers[CYCLE_MARKER_ID] = marker(OLD)
    h.audited.listedOnly += listedFile("stray", dataset = OLD.value)
    h.audited.failOnce("delete", GoogleApiError.NotFound)

    h.run(CycleMode.CheckOnly)

    assertTrue(h.telemetry.events.none { it.key == SyncEventKey.ERASE_STRAY_REMOVED })
  }

  @Test
  fun `the compactor's listing returns the stop and creates no base`() = withCycle { h ->
    h.realCompaction = true
    seedOwnBase(h)
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-9", foreignStamp(10)))
    h.tuning = LOW
    val created = h.audited.createdLog.size
    h.audited.log.clear()
    h.audited.atListing(2) { h.audited.markers[CYCLE_MARKER_ID] = marker(OWN) }

    assertEquals(SyncStatus.ErasedElsewhere, h.run())

    assertEquals(2, h.audited.count("list"), "the cycle's listing and the compactor's")
    assertEquals(created, h.audited.createdLog.size)
    assertEquals(CompactionPhase.None, h.stateStore.read()?.compactionPhase)
    assertEquals(1, h.erasures.size)
  }

  @Test
  fun `the compactor's listing after an upload returns the stop and compacts nothing`() =
      withCycle { h ->
        h.realCompaction = true
        seedOwnBase(h)
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-9", foreignStamp(10)))
        h.fixture.write(movimientoAggregate("mov-8", ownStamp(30)))
        h.tuning = LOW
        val created = h.audited.createdLog.size
        // The cycle's listing, the one after the upload (which the plan reuses), then the
        // compactor's.
        h.audited.atListing(3) { h.audited.markers[CYCLE_MARKER_ID] = marker(OWN) }

        assertEquals(SyncStatus.ErasedElsewhere, h.run())

        assertEquals(created + 1, h.audited.createdLog.size, "only the change file was created")
        assertEquals(SyncFileKind.Change, h.audited.createdLog.last().second)
        assertEquals(1, h.erasures.size)
      }

  @Test
  fun `the cleanup's superseder listing returns the stop and deletes nothing of its set`() =
      withCycle { h ->
        h.realCompaction = true
        seedOwnBase(h)
        ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-9", foreignStamp(10)))
        h.tuning = LOW
        h.atCheckpoint = { point ->
          if (point == SyncCheckpoint.AfterAcknowledge) {
            h.atCheckpoint = {}
            h.audited.failAlways("delete", GoogleApiError.PermissionDenied)
          }
        }
        assertEquals(SyncStatus.Failed("permission_denied", retryable = false), h.run())
        assertEquals(setOf("chg-1"), h.stateStore.cleanupIds())
        val ours = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        ForeignWriter(h.audited)
            .base(
                "base-g",
                h.fixture.database.selectAllAggregates().filter { it.stamp != ChangeStamp.SEED },
                manifest = listOf("gen-1", ours, "chg-1"),
                supersedes = listOf("gen-1"),
            )
        h.audited.stored.remove(ours)
        h.audited.failAlways("delete", null)
        h.tuning = CompactionTuning.Default
        h.audited.log.clear()
        h.audited.atListing(2) { h.audited.markers[CYCLE_MARKER_ID] = marker(OWN) }

        assertEquals(SyncStatus.ErasedElsewhere, h.run())

        assertEquals(
            listOf("list", "metadata", "list"),
            h.audited.log.filter { it != "download" && it != "delete" },
        )
        assertEquals(setOf("chg-1"), h.stateStore.cleanupIds(), "the cleanup never ran")
        assertNull(h.stateStore.read()?.pause)
        assertEquals(1, h.erasures.size)
      }

  @Test
  fun `a marker that names only another dataset changes nothing about the cycle`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.markers[CYCLE_MARKER_ID] = marker(OLD)

        assertIs<SyncStatus.UpToDate>(h.run())

        assertEquals(emptyList(), h.erasures)
        assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds())
      }

  private suspend fun seedOwnBase(h: CycleHarness) {
    h.fixture.write(
        movimientoAggregate("mov-0", ownStamp(1)),
        cuentaAggregate("cue-a", ownStamp(3)),
    )
    assertIs<SyncStatus.UpToDate>(h.run())
  }
}
