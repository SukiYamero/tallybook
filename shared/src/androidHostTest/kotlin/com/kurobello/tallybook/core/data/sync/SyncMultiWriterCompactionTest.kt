package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val LOW =
    object : CompactionTuning {
      override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
      override val forceHashMismatch = false
    }

private val LOWER_DATASET = checkNotNull(DatasetId.parse("dataset-0"))

/**
 * Compaction and cleanup once other devices' files are in the listing and the local rows. Every
 * test runs the production cycle over a file-backed dataset and a fake Drive, plays the other
 * device with [ForeignWriter], and checks the fake Drive's delete audit: each delete hit a file in
 * the manifest of a base this device had already verified.
 */
class SyncMultiWriterCompactionTest {

  @Test
  fun `an absorbed file of another dataset is folded against its own dataset`() = withMulti { h ->
    seedOwnBase(h)
    val writer = ForeignWriter(h.audited, datasetId = LOWER_DATASET)
    val former = movimientoAggregate("mov-old", foreignStamp(3))
    writer.base("old-b", listOf(former))
    h.fixture.write(former)
    h.fixture.clearOutbox()
    h.stateStore.stage(
        StagedFile(
            "old-b",
            SyncFileKind.Base,
            cycleDigestsOf(h.audited.stored.getValue("old-b").bytes),
        ),
        emptyMap(),
        StagedPlan.Empty,
    )
    h.stateStore.acknowledgeStaged(h.wall.now())
    h.tuning = LOW

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertNull(h.stateStore.read()?.pause)
    assertTrue("old-b" in h.audited.downloaded)
    val merged = verified(h)
    assertTrue("old-b" in manifestOf(h, merged))
    assertTrue(h.envelope(merged).aggregates.any { it.key == former.key })
    assertTrue("old-b" in h.audited.deleted)
    assertDeletesProven(h)
  }

  @Test
  fun `a foreign protection base that was never downloaded is in the manifest and the cleanup`() =
      withMulti { h ->
        val writer = ForeignWriter(h.audited)
        val older = movimientoAggregate("mov-p", foreignStamp(1))
        val newer = movimientoAggregate("mov-c", foreignStamp(2))
        writer.base("base-p", listOf(older))
        writer.base(
            "base-c",
            listOf(older, newer),
            manifest = listOf("base-p"),
            supersedes = listOf("base-p"),
        )
        writer.change("chg-1", movimientoAggregate("mov-n", foreignStamp(5)))
        h.tuning = LOW

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(setOf("base-c", "chg-1"), h.audited.downloaded.toSet())
        val merged = verified(h)
        assertEquals(setOf("base-c", "base-p", "chg-1"), manifestOf(h, merged))
        assertEquals(setOf("base-c"), supersedesOf(h, merged))
        assertEquals(setOf("base-p", "chg-1"), h.audited.deleted.toSet())
        assertEquals(emptyList(), h.telemetry.events)
        assertDeletesProven(h)
      }

  @Test
  fun `a protection base its superseder's manifest omits is applied and compaction goes on`() =
      withMulti { h ->
        val writer = ForeignWriter(h.audited)
        val older = movimientoAggregate("mov-p", foreignStamp(1))
        val newer = movimientoAggregate("mov-c", foreignStamp(2))
        writer.base("base-p", listOf(older))
        writer.base(
            "base-c",
            listOf(older, newer),
            manifest = emptyList(),
            supersedes = listOf("base-p"),
        )
        writer.change("chg-1", movimientoAggregate("mov-n", foreignStamp(5)))
        h.tuning = LOW

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(SyncFileKind.Base, h.stateStore.appliedFiles()["base-p"])
        assertEquals(emptyList(), h.telemetry.events)
        val merged = verified(h)
        assertEquals(setOf("base-c", "base-p", "chg-1"), manifestOf(h, merged))
        assertEquals(setOf("base-p", "chg-1"), h.audited.deleted.toSet())
        assertEquals(1, h.audited.created().count { it == SyncFileKind.Base })
        assertDeletesProven(h)

        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(1, h.audited.created().count { it == SyncFileKind.Base })
      }

  @Test
  fun `a plan that names an unapplied file is refused before any request`() = withMulti { h ->
    seedOwnBase(h)
    h.cycle()
    val compactor = checkNotNull(h.compactor)
    val plan =
        CompactionPlan(
            manifest = listOf("gen-1", "never-applied"),
            download = listOf("gen-1"),
            supersedes = listOf("gen-1"),
            cleanup = listOf("never-applied"),
        )
    h.audited.log.clear()

    repeat(2) {
      val status = compactor.compact(DriveAccessGrant("t", GoogleScopes.driveAccess), plan)

      assertIs<SyncStatus.UpToDate>(status)
    }

    assertEquals(emptyList(), h.audited.log)
    assertEquals(emptyList(), h.audited.deleted)
    assertEquals(
        listOf(SyncReasonCode.UNKNOWN, SyncReasonCode.UNKNOWN),
        h.telemetry.events.filter { it.key == SyncEventKey.COMPACTION_ABORTED }.map { it.reason },
    )
    assertTrue("never-applied" !in h.telemetry.text())
    assertNull(h.stateStore.read()?.staged)
    assertNull(h.stateStore.read()?.pause)
  }

  @Test
  fun `a manifest that names a file the fresh listing no longer shows is never uploaded`() =
      withMulti { h ->
        val writer = ForeignWriter(h.audited)
        val rows = movimientoAggregate("mov-c", foreignStamp(2))
        writer.change("chg-covered", rows)
        writer.base("base-c", listOf(rows), manifest = listOf("chg-covered"))
        writer.change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
        h.tuning = LOW
        h.onListing(2) { h.audited.stored.remove("chg-covered") }

        assertIs<SyncStatus.UpToDate>(h.run())

        assertEquals(setOf("base-c"), bases(h))
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(
            listOf(SyncReasonCode.DOWNLOAD_MISSING),
            h.telemetry.events
                .filter { it.key == SyncEventKey.COMPACTION_ABORTED }
                .map { it.reason },
        )
      }

  @Test
  fun `a file listed since the plan is neither downloaded superseded nor deleted`() =
      withMulti { h ->
        seedOwnBase(h)
        val writer = ForeignWriter(h.audited)
        writer.change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
        h.tuning = LOW
        h.onListing(2) { writer.change("late-F", movimientoAggregate("late", foreignStamp(700))) }

        assertIs<SyncStatus.UpToDate>(h.run())

        val merged = verified(h)
        assertTrue("late-F" !in manifestOf(h, merged))
        assertTrue("late-F" !in supersedesOf(h, merged))
        assertTrue("late-F" !in h.audited.downloaded)
        assertTrue("late-F" !in h.audited.deleted)
        assertTrue("late-F" in h.audited.stored)
        assertEquals(listOf("chg-1"), h.audited.deleted)
        assertDeletesProven(h)
      }

  @Test
  fun `rows that lost to a foreign row and rows that won both fold to the local hash`() =
      withMulti { h ->
        seedOwnBase(h)
        h.fixture.write(
            movimientoAggregate("mov-lose", ownStamp(5)),
            movimientoAggregate("mov-win", ownStamp(50)),
        )
        ForeignWriter(h.audited)
            .change(
                "chg-1",
                movimientoAggregate("mov-lose", foreignStamp(9)),
                movimientoAggregate("mov-win", foreignStamp(8)),
            )
        h.tuning = LOW

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(foreignStamp(9), h.fixture.stamps().getValue("movimiento:mov-lose"))
        assertEquals(ownStamp(50), h.fixture.stamps().getValue("movimiento:mov-win"))
        assertEquals(emptyList(), h.telemetry.events)
        val merged = verified(h)
        val rows = h.envelope(merged).aggregates.associate { it.key.id to it.root.updatedAt }
        assertEquals(foreignStamp(9), rows["mov-lose"])
        assertEquals(ownStamp(50), rows["mov-win"])
        assertEquals(
            listOf(SyncFileKind.Base, SyncFileKind.Change, SyncFileKind.Base),
            h.audited.created(),
        )
        assertTrue("chg-1" in h.audited.deleted)
        assertDeletesProven(h)
      }

  @Test
  fun `a file another device's cleanup deleted folds through the foreign base that holds it`() =
      withMulti { h ->
        deletedByForeignCompaction(h)

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(emptyList(), h.telemetry.events)
        val merged = verified(h)
        assertEquals(setOf("gen-1", "base-f", "chg-2"), manifestOf(h, merged))
        assertEquals(setOf("gen-1", "chg-2"), h.audited.deleted.toSet())
        assertEquals(emptyList(), h.fixture.outbox().toList())
        assertTrue("base-f" in h.audited.stored)
        assertDeletesProven(h)
      }

  @Test
  fun `the same file with the foreign base not listed yet pauses with zero deletes`() =
      withMulti { h ->
        deletedByForeignCompaction(h)
        h.audited.unlisted += "base-f"

        val status = h.run()

        assertEquals(SyncStatus.CouldNotVerify, status)
        assertEquals(SyncPause.CouldNotVerify, h.stateStore.read()?.pause)
        assertEquals(listOf(2.seconds), h.relistDelays)
        assertEquals(emptyList(), h.audited.deleted)
        val event = h.telemetry.events.single { it.key == SyncEventKey.HASH_MISMATCH }
        assertEquals(SyncStep.COMPACT, event.step)
        assertTrue("mov-a" !in h.telemetry.text() && "base-f" !in h.telemetry.text())
        assertEquals(setOf("gen-1"), bases(h) - "base-f")
      }

  @Test
  fun `ten current bases fold into one that supersedes eight and the next round finishes the job`() =
      withMulti { h ->
        val writer = ForeignWriter(h.audited)
        val ids = List(10) { "b%02d".format(it) }
        ids.forEachIndexed { i, id ->
          writer.base(id, listOf(movimientoAggregate("mov-$id", foreignStamp(i + 1))))
        }

        val first = h.run()

        assertIs<SyncStatus.UpToDate>(first, first.toString())
        val round1 = verified(h)
        assertEquals(ids.take(8).toSet(), supersedesOf(h, round1))
        assertEquals(ids.toSet(), manifestOf(h, round1))
        assertEquals(2 * ids.size, h.audited.downloaded.count { it in ids })
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(ids.toSet() + round1, bases(h))
        assertEquals(emptyList(), h.telemetry.events)

        writer.change("chg-1", movimientoAggregate("mov-chg", foreignStamp(40)))
        h.tuning = LOW
        val second = h.run()

        assertIs<SyncStatus.UpToDate>(second, second.toString())
        val round2 = verified(h)
        assertEquals(setOf("b08", "b09", round1), supersedesOf(h, round2))
        assertEquals(ids.take(8).toSet() + "chg-1", h.audited.deleted.toSet())
        assertEquals(setOf("b08", "b09", round1, round2), bases(h))
        assertEquals(emptyList(), h.telemetry.events)
        assertDeletesProven(h)
      }

  @Test
  fun `a change uploaded at any point of a compaction survives it and goes only through a later manifest`() {
    Interleaving.entries.forEach { point ->
      withMulti { h ->
        seedOwnBase(h)
        val writer = ForeignWriter(h.audited)
        writer.change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
        writer.change("chg-2", movimientoAggregate("mov-2", foreignStamp(11)))
        h.tuning = LOW
        h.interleave(point) {
          writer.change("late-F", movimientoAggregate("late", foreignStamp(700)))
        }

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, "$point $status")
        val merged = verified(h)
        assertEquals(setOf("gen-1", merged), bases(h), "$point")
        assertEquals(setOf("chg-1", "chg-2"), h.audited.deleted.toSet(), "$point")
        assertTrue("late-F" in h.audited.stored, "$point")
        assertTrue("late-F" !in h.audited.downloaded, "$point")
        assertTrue("late-F" !in manifestOf(h, merged), "$point")
        assertEquals(emptySet(), h.stateStore.cleanupIds(), "$point")
        assertDeletesProven(h)

        h.tuning = CompactionTuning.Default
        assertIs<SyncStatus.UpToDate>(h.run(), "$point")
        assertTrue("movimiento:late" in h.fixture.stamps(), "$point")
        assertTrue("late-F" in h.audited.stored, "$point")
        assertEquals(setOf("chg-1", "chg-2"), h.audited.deleted.toSet(), "$point")

        h.tuning = LOW
        assertIs<SyncStatus.UpToDate>(h.run(), "$point")
        val later = verified(h)
        assertTrue("late-F" in manifestOf(h, later), "$point")
        assertTrue("late-F" in h.audited.deleted, "$point")
        assertDeletesProven(h)
        assertEquals(emptyList(), h.telemetry.events, "$point")
        assertTrue("late-F" !in h.telemetry.text(), "$point")
      }
    }
  }

  @Test
  fun `another device compacting before our cleanup leaves its base and our own deletes covered`() {
    listOf(true, false).forEach { foreignCleansFirst ->
      withMulti { h ->
        val foreign = compactedByBothDevices(h, foreignCleansFirst)

        assertIs<SyncStatus.UpToDate>(foreign.status, "$foreignCleansFirst ${foreign.status}")
        assertEquals(emptySet(), h.stateStore.cleanupIds(), "$foreignCleansFirst")
        assertEquals(CompactionPhase.None, h.stateStore.read()?.compactionPhase)
        assertEquals(setOf("gen-1", foreign.ours, "base-g"), bases(h), "$foreignCleansFirst")
        assertTrue("base-g" !in h.audited.deleted && foreign.ours !in h.audited.deleted)
        assertEquals(
            if (foreignCleansFirst) listOf("chg-2") else listOf("chg-1", "chg-2"),
            h.audited.deleted,
            "$foreignCleansFirst",
        )
        assertEquals(setOf("gen-1"), supersedesOf(h, foreign.ours), "$foreignCleansFirst")
        assertEquals(setOf("gen-1"), supersedesOf(h, "base-g"), "$foreignCleansFirst")
        assertDeletesProven(h)

        // The next plan folds both bases and removes the protection base they share.
        h.tuning = CompactionTuning.Default
        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(setOf("base-g", foreign.ours), bases(h) - "gen-1")
        ForeignWriter(h.audited).change("chg-3", movimientoAggregate("mov-3", foreignStamp(30)))
        h.tuning = LOW

        assertIs<SyncStatus.UpToDate>(h.run(), "$foreignCleansFirst")

        val third = verified(h)
        assertEquals(setOf(foreign.ours, "base-g"), supersedesOf(h, third), "$foreignCleansFirst")
        assertTrue("gen-1" in h.audited.deleted && "chg-3" in h.audited.deleted)
        assertEquals(setOf(foreign.ours, "base-g", third), bases(h), "$foreignCleansFirst")
        assertEquals(emptyList(), h.telemetry.events, "$foreignCleansFirst")
        assertDeletesProven(h)
      }
    }
  }

  @Test
  fun `a verified base that a listed base supersedes is dropped quietly and the cycle is up to date`() =
      withMulti { h ->
        val status = replacedMidCleanup(h, supersedes = { ours -> listOf("gen-1", ours) })

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertCleanupDropped(h)
      }

  @Test
  fun `a superseder that only its known manifest names also drops the set quietly`() =
      withMulti { h ->
        stalledCleanupThenReplaced(h)

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertCleanupDropped(h)
      }

  @Test
  fun `a base that a newer listed base already superseded still explains the missing one`() =
      withMulti { h ->
        val status =
            replacedMidCleanup(h, supersedes = { ours -> listOf("gen-1", ours) }) {
              ForeignWriter(h.audited)
                  .base(
                      "base-h",
                      localAggregates(h),
                      manifest = listOf("base-g"),
                      supersedes = listOf("base-g"),
                  )
            }

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertCleanupDropped(h)
      }

  @Test
  fun `a verified base that is gone with no listed superseder still abandons the set`() =
      withMulti { h ->
        val status =
            replacedMidCleanup(
                h,
                supersedes = { listOf("gen-1") },
                manifest = { listOf("gen-1", "chg-1") },
            )

        assertAbandoned(h, status)
        assertTrue(SyncBreadcrumb.CleanupSuperseded !in h.telemetry.crumbs)
      }

  @Test
  fun `a failed listing while looking for the superseder keeps the abandon`() = withMulti { h ->
    val status =
        replacedMidCleanup(h, supersedes = { ours -> listOf("gen-1", ours) }) {
          // The first listing after the acknowledgement is the upload's own re-list.
          var listings = 0
          h.audited.onList = {
            if (++listings == 2) h.audited.failAlways("list", GoogleApiError.Network)
          }
        }

    assertAbandoned(h, status)
  }

  @Test
  fun `a verified base listed with another manifest digest abandons the set`() = withMulti { h ->
    seedOwnBase(h)
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
    h.tuning = LOW
    h.atCheckpoint = { point ->
      if (point == SyncCheckpoint.AfterAcknowledge) {
        val ours = verified(h)
        val file = h.audited.stored.getValue(ours)
        h.audited.stored[ours] =
            StoredFile(file.properties.copy(manifestSha256 = "f".repeat(64)), file.bytes)
        h.atCheckpoint = {}
      }
    }

    val status = h.run()

    assertEquals(SyncStatus.Failed("cleanup_unverified", retryable = true), status)
    assertEquals(emptyList(), h.audited.deleted)
    assertTrue("chg-1" in h.audited.stored)
  }

  @Test
  fun `a foreign file that arrives while the cycle runs postpones compaction to the next cycle`() =
      withMulti { h ->
        seedOwnBase(h)
        h.fixture.write(movimientoAggregate("mov-own", ownStamp(30)))
        h.tuning = LOW
        val writer = ForeignWriter(h.audited)
        h.audited.onCreate = {
          h.audited.onCreate = {}
          writer.change("late-F", movimientoAggregate("late", foreignStamp(700)))
        }

        val first = h.run()

        assertIs<SyncStatus.UpToDate>(first, first.toString())
        assertEquals(listOf(SyncFileKind.Change), h.audited.created().drop(1))
        assertEquals(emptyList(), h.audited.deleted)
        assertTrue("late-F" !in h.audited.downloaded)

        val second = h.run()

        assertIs<SyncStatus.UpToDate>(second, second.toString())
        val merged = verified(h)
        assertTrue("late-F" in manifestOf(h, merged))
        assertTrue("late-F" in h.audited.deleted)
        assertDeletesProven(h)
      }

  private fun withMulti(block: suspend (CycleHarness) -> Unit) = withCycle { h ->
    h.realCompaction = true
    block(h)
  }

  /** The device's own first base, `gen-1`, with a few rows. */
  private suspend fun seedOwnBase(h: CycleHarness) {
    h.fixture.write(
        movimientoAggregate("mov-0", ownStamp(1)),
        cuentaAggregate("cue-a", ownStamp(3)),
        categoriaAggregate("cat-a", ownStamp(4)),
    )
    val first = h.run()
    assertIs<SyncStatus.UpToDate>(first, first.toString())
    assertEquals(setOf("gen-1"), bases(h))
  }

  /**
   * Another device applied `chg-1` here, compacted it into `base-f` and deleted it: the listing
   * shows `gen-1`, `base-f` and a new foreign change, and this device holds the rows of `chg-1`.
   */
  private suspend fun deletedByForeignCompaction(h: CycleHarness) {
    seedOwnBase(h)
    val writer = ForeignWriter(h.audited)
    writer.change("chg-1", movimientoAggregate("mov-a", foreignStamp(2)))
    assertIs<SyncStatus.UpToDate>(h.run())
    writer.base(
        "base-f",
        localAggregates(h),
        manifest = listOf("gen-1", "chg-1"),
        supersedes = listOf("gen-1"),
    )
    h.audited.stored.remove("chg-1")
    writer.change("chg-2", movimientoAggregate("mov-b", foreignStamp(4)))
    h.tuning = LOW
  }

  private class BothDevices(val status: SyncStatus, val ours: String)

  /**
   * Both devices compact the listing of `gen-1`, `chg-1` and `chg-2`: ours uploads its base and the
   * other device's `base-g` appears between our acknowledgement and our cleanup. With
   * [foreignCleansFirst] the other device has already deleted the changes it names, so our deletes
   * of them answer 404.
   */
  private suspend fun compactedByBothDevices(
      h: CycleHarness,
      foreignCleansFirst: Boolean,
  ): BothDevices {
    seedOwnBase(h)
    val writer = ForeignWriter(h.audited)
    writer.change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
    writer.change("chg-2", movimientoAggregate("mov-2", foreignStamp(11)))
    h.tuning = LOW
    var ours = ""
    h.atCheckpoint = { point ->
      if (point == SyncCheckpoint.AfterAcknowledge) {
        h.atCheckpoint = {}
        ours = verified(h)
        writer.base(
            "base-g",
            localAggregates(h),
            manifest = listOf("gen-1", "chg-1", "chg-2"),
            supersedes = listOf("gen-1"),
        )
        if (foreignCleansFirst) {
          h.audited.stored.remove("chg-1")
          h.audited.failOnce("delete", GoogleApiError.NotFound)
        }
      }
    }
    return BothDevices(h.run(), ours)
  }

  /**
   * Our compaction is acknowledged and, before its cleanup, another device's `base-g` replaces our
   * base on Drive: the listing shows `base-g` and not our base. [then] runs once that is done.
   */
  private suspend fun replacedMidCleanup(
      h: CycleHarness,
      supersedes: (String) -> List<String>,
      manifest: (String) -> List<String> = { listOf("gen-1", it, "chg-1") },
      then: () -> Unit = {},
  ): SyncStatus {
    seedOwnBase(h)
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
    h.tuning = LOW
    h.atCheckpoint = { point ->
      if (point == SyncCheckpoint.AfterAcknowledge) {
        h.atCheckpoint = {}
        val ours = verified(h)
        ForeignWriter(h.audited)
            .base("base-g", localAggregates(h), manifest(ours), supersedes(ours))
        h.audited.stored.remove(ours)
        then()
      }
    }
    return h.run()
  }

  /**
   * Our cleanup stalls on a permission error with `chg-1` pending; then `base-g`, which lists only
   * `gen-1` as superseded but whose manifest names our base, replaces ours. The next cycle applies
   * `base-g` before it looks at the cleanup, so its manifest is known by then.
   */
  private suspend fun stalledCleanupThenReplaced(h: CycleHarness) {
    seedOwnBase(h)
    ForeignWriter(h.audited).change("chg-1", movimientoAggregate("mov-1", foreignStamp(10)))
    h.tuning = LOW
    h.atCheckpoint = { point ->
      if (point == SyncCheckpoint.AfterAcknowledge) {
        h.atCheckpoint = {}
        h.audited.failAlways("delete", GoogleApiError.PermissionDenied)
      }
    }
    assertEquals(SyncStatus.Failed("permission_denied", retryable = false), h.run())
    assertEquals(setOf("chg-1"), h.stateStore.cleanupIds())
    val ours = verified(h)
    ForeignWriter(h.audited)
        .base(
            "base-g",
            localAggregates(h),
            manifest = listOf("gen-1", ours, "chg-1"),
            supersedes = listOf("gen-1"),
        )
    h.audited.stored.remove(ours)
    h.audited.failAlways("delete", null)
    h.tuning = CompactionTuning.Default
  }

  private suspend fun assertCleanupDropped(h: CycleHarness) {
    assertEquals(emptyList(), h.audited.deleted)
    assertEquals(emptySet(), h.stateStore.cleanupIds())
    assertEquals(CompactionPhase.None, h.stateStore.read()?.compactionPhase)
    assertNull(h.stateStore.read()?.pause)
    assertTrue("chg-1" in h.audited.stored && "gen-1" in h.audited.stored)
    assertEquals(emptyList(), h.telemetry.events)
    assertTrue(SyncBreadcrumb.CleanupSuperseded in h.telemetry.crumbs)
    assertDeletesProven(h)
  }

  private fun assertAbandoned(h: CycleHarness, status: SyncStatus) {
    assertEquals(SyncStatus.Failed("cleanup_unverified", retryable = true), status)
    assertEquals(emptyList(), h.audited.deleted)
    assertEquals(emptySet(), h.stateStore.cleanupIds())
    assertTrue("chg-1" in h.audited.stored && "gen-1" in h.audited.stored)
    val abort = h.telemetry.events.single { it.key == SyncEventKey.COMPACTION_ABORTED }
    assertEquals(SyncStep.CLEANUP, abort.step)
    assertEquals(mapOf(SyncCountKey.PENDING to 1), abort.counts)
    assertTrue("chg-1" !in h.telemetry.text() && "base-g" !in h.telemetry.text())
  }

  private suspend fun verified(h: CycleHarness): String =
      checkNotNull(h.stateStore.read()?.verifiedBaseFileId)

  private fun bases(h: CycleHarness): Set<String> =
      h.audited.stored.filterValues { it.properties.kind == SyncFileKind.Base }.keys.toSet()

  private fun manifestOf(h: CycleHarness, id: String): Set<String> =
      checkNotNull(h.envelope(id).base).manifest.toSet()

  private fun supersedesOf(h: CycleHarness, id: String): Set<String> =
      checkNotNull(h.envelope(id).base).supersedes.toSet()

  private fun localAggregates(h: CycleHarness): List<SyncAggregate> =
      h.fixture.database.selectAllAggregates().filter { it.stamp != ChangeStamp.SEED }

  /** Every delete hit a file in the manifest of a base that was already verified. */
  private fun assertDeletesProven(h: CycleHarness) {
    h.deleteAudit.forEach { audit ->
      if (audit.id == audit.stagedId) return@forEach
      assertTrue(audit.verifiedBase != null, "no verified base when ${audit.id} was deleted")
      assertTrue(audit.id != audit.verifiedBase, "the verified base itself was deleted")
      assertTrue(
          audit.id in audit.verifiedManifest,
          "${audit.id} is not in the manifest of ${audit.verifiedBase}",
      )
    }
  }

  private fun CycleHarness.envelope(id: String): SyncEnvelope {
    val file = audited.stored.getValue(id)
    val expectation = SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, file.properties.sha256)
    return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
  }

  private fun AuditedRemote.created(): List<SyncFileKind> = createdLog.map { it.second }
}

/** Where, inside one compaction, another device's change reaches Drive. */
private enum class Interleaving {
  FreshListing,
  BeforeFold,
  AfterCreate,
  AfterAcknowledge,
  MidCleanup,
}

/** Runs [action] when the [nth] listing from now starts: the cycle's own is the first. */
private fun CycleHarness.onListing(nth: Int, action: () -> Unit) {
  val target = audited.count("list") + nth
  audited.onList = { if (audited.count("list") == target) action() }
}

/** Runs [upload] once, at [point] of the compaction this harness's next cycle performs. */
private fun CycleHarness.interleave(point: Interleaving, upload: () -> Unit) {
  var done = false
  fun once() {
    if (!done) {
      done = true
      upload()
    }
  }
  when (point) {
    Interleaving.FreshListing -> onListing(2) { once() }
    Interleaving.BeforeFold -> audited.onDownload = { if (it == "gen-1") once() }
    else -> atCheckpoint = { if (it == CHECKPOINT_OF[point]) once() }
  }
}

private val CHECKPOINT_OF =
    mapOf(
        Interleaving.AfterCreate to SyncCheckpoint.AfterCreate,
        Interleaving.AfterAcknowledge to SyncCheckpoint.AfterAcknowledge,
        Interleaving.MidCleanup to SyncCheckpoint.AfterCleanupDelete,
    )
