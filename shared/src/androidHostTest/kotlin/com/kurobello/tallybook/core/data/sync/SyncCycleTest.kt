package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncOutcome
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException

/** The post-upload re-list closes every uploading cycle. */
private val UPLOAD_CALLS = listOf("list", "generateIds", "create", "list")

class SyncCycleTest {

  @Test
  fun `a first cycle uploads the base and the next one only a change file`() = withCycle { h ->
    h.fixture.write(
        movimientoAggregate("mov-1", ownStamp(1)),
        movimientoAggregate("mov-0", ownStamp(2)),
    )
    val stamps = h.fixture.stamps()

    val first = h.run()

    assertIs<SyncStatus.UpToDate>(first, first.toString())
    assertEquals(UPLOAD_CALLS, h.audited.log)
    assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds())
    assertEquals("gen-1", h.stateStore.read()?.verifiedBaseFileId)
    assertEquals(emptySet(), h.fixture.outbox())
    assertEquals(stamps, h.fixture.stamps())
    assertEquals(
        listOf("movimiento:mov-0", "movimiento:mov-1"),
        h.envelope("gen-1").aggregates.map { "${it.key.table}:${it.key.id}" },
    )

    h.audited.log.clear()
    h.fixture.write(movimientoAggregate("mov-2", ownStamp(10)))
    val second = h.run()

    assertIs<SyncStatus.UpToDate>(second)
    assertEquals(UPLOAD_CALLS, h.audited.log)
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), h.audited.createdKinds())
    assertEquals(
        listOf("movimiento:mov-2"),
        h.envelope("gen-2").aggregates.map { "${it.key.table}:${it.key.id}" },
    )
    assertEquals(1, h.userInfoCalls)
  }

  @Test
  fun `the first base carries its content hash and a manifest digest`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()

    val file = h.audited.stored.getValue("gen-1").properties
    val base = checkNotNull(h.envelope("gen-1").base)
    assertEquals(base.contentHash, file.contentHash)
    assertEquals(manifestDigest(emptyList()), file.manifestSha256)
    assertEquals(emptyList(), file.supersedes)
  }

  @Test
  fun `an edit during the upload stays in the outbox and publishes next`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(10)))
    h.audited.onCreate = { h.fixture.write(movimientoAggregate("mov-1", ownStamp(500))) }

    val during = h.run()

    assertEquals(SyncStatus.Pending, during)
    assertEquals(
        setOf("movimiento" to "mov-1"),
        h.fixture.outbox().map { it.table to it.id }.toSet(),
    )

    h.audited.onCreate = {}
    val next = h.run()

    assertIs<SyncStatus.UpToDate>(next)
    assertEquals(emptySet(), h.fixture.outbox())
    assertEquals(ownStamp(500), h.envelope("gen-3").aggregates.single().root.updatedAt)
  }

  @Test
  fun `a normal cycle with nothing to publish lists once and writes nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.audited.log.clear()

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status)
    assertEquals(listOf("list"), h.audited.log)
  }

  @Test
  fun `check only lists and never creates`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    val outbox = h.fixture.outbox()

    val status = h.run(CycleMode.CheckOnly)

    assertEquals(SyncStatus.Pending, status)
    assertEquals(listOf("list"), h.audited.log)
    assertEquals(outbox, h.fixture.outbox())
    assertNull(h.stateStore.read()?.staged)
  }

  @Test
  fun `check only reports a clean dataset as up to date`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.audited.log.clear()

    assertIs<SyncStatus.UpToDate>(h.run(CycleMode.CheckOnly))
    assertEquals(listOf("list"), h.audited.log)
  }

  @Test
  fun `publish only uploads but never cleans up or compacts`() = withCycle { h ->
    val compaction = RecordingCompaction().also { h.compaction = it }
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    seedAppliedChanges(h, 50)
    seedPendingCleanup(h)
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(20)))

    val status = h.run(CycleMode.PublishOnly)

    assertIs<SyncStatus.UpToDate>(status)
    assertEquals(SyncFileKind.Change, h.audited.createdKinds().last())
    assertEquals(emptyList(), compaction.calls)
  }

  @Test
  fun `a cycle that cleans up leaves the due compaction to the next cycle`() = withCycle { h ->
    val compaction = RecordingCompaction().also { h.compaction = it }
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    seedAppliedChanges(h, 50)
    seedPendingCleanup(h)
    h.audited.log.clear()

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status)
    assertEquals(listOf("list"), h.audited.log)
    assertEquals(listOf("cleanUp"), compaction.calls)

    h.stateStore.removeCleanup("old-1")
    h.audited.log.clear()
    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(listOf("list"), h.audited.log)
    assertEquals(listOf("cleanUp", "compact"), compaction.calls)
    val plan = compaction.plans.single()
    assertTrue(plan.manifest.containsAll((1..50).map { "chg-$it" }))
    assertEquals(listOf("gen-1"), plan.supersedes)
  }

  @Test
  fun `the upload that makes compaction due is listed again before the plan`() = withCycle { h ->
    val compaction = RecordingCompaction().also { h.compaction = it }
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    seedAppliedChanges(h, 49)
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(20)))
    h.audited.log.clear()

    h.run()

    assertEquals(
        listOf("list", "generateIds", "create", "list", "list"),
        h.audited.log,
        "The post-upload re-list, then the planning listing",
    )
    val plan = compaction.plans.single()
    assertTrue("gen-2" in plan.manifest)
    assertEquals(51, plan.manifest.size)
  }

  @Test
  fun `a cycle that is not due never compacts`() = withCycle { h ->
    val compaction = RecordingCompaction().also { h.compaction = it }
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(20)))

    h.run()

    assertEquals(emptyList(), compaction.calls)
  }

  @Test
  fun `a compaction that reports a problem ends the cycle with its status`() = withCycle { h ->
    h.compaction = RecordingCompaction(SyncStatus.CouldNotVerify)
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    seedAppliedChanges(h, 50)

    assertEquals(SyncStatus.CouldNotVerify, h.run())
  }

  @Test
  fun `a newer format file pauses without a create or a delete and reports once`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly += listedFile("future-file", formatVersion = 2)

        val status = h.run()

        assertEquals(SyncStatus.UpdateRequired, status)
        assertEquals(SyncPause.UpdateRequired, h.stateStore.read()?.pause)
        assertNoWrites(h)
        val event = h.telemetry.events.single()
        assertEquals(SyncEventKey.NEWER_FORMAT, event.key)
        assertEquals(2, event.formatVersion)
        assertEquals(
            listOf(
                SyncBreadcrumb.CycleStart,
                SyncBreadcrumb.Pause(SyncPause.UpdateRequired),
                SyncBreadcrumb.CycleEnd(SyncStep.ANALYZE, SyncOutcome.UPDATE_REQUIRED),
            ),
            h.telemetry.crumbs,
        )
        assertTrue("future-file" !in h.telemetry.text())
      }

  @Test
  fun `an unknown kind of file also pauses the dataset`() = withCycle { h ->
    h.audited.listedOnly += SyncFile.Unrecognized("odd-file", "snapshot", null)

    assertEquals(SyncStatus.UpdateRequired, h.run())
    assertNoWrites(h)
  }

  @Test
  fun `a listed access check file does not pause the cycle`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly += SyncFile.Unrecognized("check-file", ACCESS_CHECK_KIND, null)

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertNull(h.stateStore.read()?.pause)
    assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds())
    assertEquals(0, h.audited.count("delete"), "delete")
    assertTrue(h.telemetry.events.none { it.key == SyncEventKey.NEWER_FORMAT })
  }

  @Test
  fun `a higher dataset's files are ignored because the other device converges into this one`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("other-base", dataset = "dataset-2", kind = SyncFileKind.Base)

        assertIs<SyncStatus.UpToDate>(h.run())

        assertNull(h.stateStore.read()?.pause)
        assertEquals(emptyList(), h.convergenceRequests)
        assertEquals(0, h.audited.count("download"))
        assertEquals(emptyList(), checkNotNull(h.envelope("gen-1").base).manifest)
      }

  @Test
  fun `a lower dataset's files end the cycle as converging and persist no pause`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = "dataset-0", kind = SyncFileKind.Base)

        assertEquals(SyncStatus.Converging, h.run())

        assertEquals(listOf(checkNotNull(DatasetId.parse("dataset-0"))), h.convergenceRequests)
        assertNull(h.stateStore.read()?.pause)
        assertEquals(listOf("list"), h.audited.log)
        assertEquals(setOf(AggregateKey("movimiento", "mov-1")), h.fixture.outbox())

        assertEquals(SyncStatus.Converging, h.run())
        assertEquals(2, h.convergenceRequests.size)
        assertNoWrites(h)
      }

  @Test
  fun `a listed file that Drive keeps answering for but never serves ends the cycle pending`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly += listedFile("other-device-change")

        assertEquals(SyncStatus.Pending, h.run())

        assertNull(h.stateStore.read()?.pause)
        assertEquals(3, h.audited.count("list"))
        assertEquals(listOf(RELIST_DELAY, RELIST_DELAY), h.applyDelays)
        assertNoWrites(h)
      }

  @Test
  fun `a base the listing has not caught up with is never uploaded twice`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run())
    h.audited.unlisted += "gen-1"
    h.fixture.write(movimientoAggregate("mov-2", ownStamp(10)))

    assertEquals(SyncStatus.Pending, h.run())

    assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds())
    assertEquals(1, h.audited.count("create"))
    assertNull(h.stateStore.read()?.pause)

    h.audited.unlisted.clear()
    assertIs<SyncStatus.UpToDate>(h.run())
    assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), h.audited.createdKinds())
  }

  @Test
  fun `a settled base joins the known bases and a compaction replaces the ones it supersedes`() =
      withCycle { h ->
        h.stateStore.stage(
            StagedFile("base-1", SyncFileKind.Base, Digests("s", "m", 1)),
            emptyMap(),
            StagedPlan(emptyMap(), emptySet(), emptySet()),
        )
        h.stateStore.acknowledgeStaged(h.wall.now())
        assertEquals(listOf("base-1"), h.stateStore.read()?.lastKnownBases)

        h.stateStore.stage(
            StagedFile("base-2", SyncFileKind.Base, Digests("s", "m", 1)),
            emptyMap(),
            StagedPlan(emptyMap(), setOf("base-1"), emptySet()),
        )
        h.stateStore.acknowledgeStaged(h.wall.now())

        assertEquals(listOf("base-2"), h.stateStore.read()?.lastKnownBases)
      }

  @Test
  fun `a corrupt upload the listing still shows after its delete is not a choice to make`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listingLagsOnDelete = true
        h.audited.corruptNextCreate = true
        assertEquals(SyncStatus.Failed("upload_mismatch", retryable = true), h.run())
        assertEquals(listOf("gen-1"), h.audited.staleListed.map { it.fileId })

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertNull(h.stateStore.read()?.pause)
        assertEquals("gen-2", h.stateStore.read()?.verifiedBaseFileId)
        assertEquals(setOf("gen-2"), h.audited.stored.keys)
      }

  @Test
  fun `a file that answers by ID keeps the cycle pending and a failed probe does not`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.staleListed += listedFile("ghost")
        h.audited.listedOnly += listedFile("alive")
        h.audited.failOnce("metadata", GoogleApiError.Network)

        assertEquals(SyncStatus.Offline, h.run())
        assertNull(h.stateStore.read()?.pause)

        assertEquals(SyncStatus.Pending, h.run())
        assertNull(h.stateStore.read()?.pause)
        assertNoWrites(h)
      }

  @Test
  fun `the first base manifest names only the files this database applied`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    applyChange(h, "chg-applied")
    h.audited.listedOnly += listedFile("chg-applied")

    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status)
    assertEquals(listOf("chg-applied"), checkNotNull(h.envelope("gen-1").base).manifest)
    h.stateStore.readTransaction { assertEquals(setOf("chg-applied"), baseManifest("gen-1")) }
  }

  @Test
  fun `an unapplied file next to the applied ones means no first base`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    applyChange(h, "chg-applied")
    h.audited.listedOnly += listedFile("chg-applied")
    h.audited.listedOnly += listedFile("chg-foreign")

    assertEquals(SyncStatus.Pending, h.run())
    assertNoWrites(h)
  }

  @Test
  fun `a device clock off by more than ten minutes pauses before any capture`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.serverTime = CYCLE_NOW + 11.minutes

    assertEquals(SyncStatus.CheckDate, h.run())
    assertEquals(SyncPause.CheckDate, h.stateStore.read()?.pause)
    assertNoWrites(h)
    assertEquals(listOf("list"), h.audited.log)
  }

  @Test
  fun `a clock check also guards the throttled cycle`() = withCycle { h ->
    h.audited.serverTime = CYCLE_NOW - 11.minutes

    assertEquals(SyncStatus.CheckDate, h.run(CycleMode.CheckOnly))
  }

  @Test
  fun `a missing server time proceeds`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.serverTime = null

    assertIs<SyncStatus.UpToDate>(h.run())
  }

  @Test
  fun `rows stamped ahead while the clock was wrong are restamped before the first base`() =
      withCycle { h ->
        val ahead = CYCLE_NOW + 365.days
        val stamp = ChangeStamp.of(ahead.toEpochMilliseconds(), 0, OWN_NODE).value
        h.fixture.write(movimientoAggregate("mov-future", stamp))

        assertIs<SyncStatus.UpToDate>(h.run())

        val published = ChangeStamp.parse(h.envelope("gen-1").aggregates.single().root.updatedAt)
        assertTrue(published.epochMillis <= (CYCLE_NOW + 10.minutes).toEpochMilliseconds())
      }

  @Test
  fun `a write stamped ahead after the repair is held back and restamped by the next cycle`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        assertIs<SyncStatus.UpToDate>(h.run())
        h.fixture.write(movimientoAggregate("mov-2", ownStamp(10)))
        val ahead = aheadStamp()
        h.beforeCapture = {
          h.beforeCapture = {}
          h.fixture.write(movimientoAggregate("mov-race", ahead))
        }

        assertEquals(SyncStatus.Pending, h.run())

        assertEquals(1, h.audited.count("create"))
        assertNull(h.stateStore.read()?.staged)
        assertEquals(ahead, h.fixture.stamps().getValue("movimiento:mov-race"))
        assertTrue(AggregateKey("movimiento", "mov-race") in h.fixture.outbox())

        assertIs<SyncStatus.UpToDate>(h.run())
        assertPublishedWithinTolerance(h, "gen-2")
      }

  @Test
  fun `a write stamped ahead after the repair never reaches the first base`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.beforeCapture = {
      h.beforeCapture = {}
      h.fixture.write(movimientoAggregate("mov-race", aheadStamp()))
    }

    assertEquals(SyncStatus.Pending, h.run())

    assertEquals(0, h.audited.count("create"))
    assertNull(h.stateStore.read()?.staged)

    assertIs<SyncStatus.UpToDate>(h.run())
    assertPublishedWithinTolerance(h, "gen-1")
  }

  @Test
  fun `without a server time nothing is held back`() = withCycle { h ->
    h.audited.serverTime = null
    h.fixture.write(movimientoAggregate("mov-1", aheadStamp()))

    assertIs<SyncStatus.UpToDate>(h.run())
  }

  @Test
  fun `one empty listing is pending and two consecutive confirmations are backups missing`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.run()
        h.run(CycleMode.CheckOnly)
        val saved = h.audited.stored.toMap()
        h.audited.stored.clear()

        assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly))
        assertEquals(1, h.stateStore.read()?.missingStreak)
        assertNull(h.stateStore.read()?.pause)

        h.audited.stored.putAll(saved)
        assertIs<SyncStatus.UpToDate>(h.run(CycleMode.CheckOnly))
        assertEquals(0, h.stateStore.read()?.missingStreak)

        h.audited.stored.clear()
        assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly))
        assertEquals(SyncStatus.BackupsMissing, h.run(CycleMode.CheckOnly))
        assertEquals(SyncPause.BackupsMissing, h.stateStore.read()?.pause)
        assertEquals(1, h.audited.count("create"))
        assertEquals(0, h.audited.count("delete"))
      }

  @Test
  fun `a base that answers by ID is listing lag and never counts`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.run()
    h.run(CycleMode.CheckOnly)
    h.audited.unlisted += "gen-1"

    repeat(3) { assertEquals(SyncStatus.Pending, h.run(CycleMode.CheckOnly)) }

    assertEquals(0, h.stateStore.read()?.missingStreak)
    assertNull(h.stateStore.read()?.pause)
    assertEquals(1, h.audited.count("create"))
  }

  @Test
  fun `a dataset too large for the cap pauses and keeps its data`() =
      withCycle(SyncCodec(maxBytes = 16)) { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        val outbox = h.fixture.outbox()

        assertEquals(SyncStatus.TooLarge, h.run())

        assertEquals(SyncPause.TooLarge, h.stateStore.read()?.pause)
        assertEquals(outbox, h.fixture.outbox())
        assertNoWrites(h)
      }

  @Test
  fun `sign out between the stage and the create sends nothing and the next cycle recovers`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.atCheckpoint = {
          if (it == SyncCheckpoint.AfterStage)
              h.links.state.value = DataOutcome.Success(AccountLink.Guest)
        }

        val status = h.run()

        assertEquals(SyncStatus.Failed("identity_mismatch", retryable = false), status)
        assertEquals(0, h.audited.count("create"))
        assertEquals("gen-1", h.stateStore.read()?.staged?.fileId)

        h.atCheckpoint = {}
        h.links.state.value = DataOutcome.Success(AccountLink.Google(accountOf("subject-A")))
        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(listOf("gen-2"), h.audited.stored.keys.toList())
        assertNull(h.stateStore.read()?.staged)
      }

  @Test
  fun `another subject between the stage and the create sends nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.atCheckpoint = {
      if (it == SyncCheckpoint.AfterStage) {
        h.links.state.value = DataOutcome.Success(AccountLink.Google(accountOf("subject-B")))
      }
    }

    assertIs<SyncStatus.Failed>(h.run())
    assertEquals(0, h.audited.count("create"))
  }

  @Test
  fun `a session that closed between the stage and the create sends nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.atCheckpoint = { if (it == SyncCheckpoint.AfterStage) h.sessionCurrent = false }

    assertEquals(SyncStatus.Pending, h.run())
    assertEquals(0, h.audited.count("create"))
    assertTrue(h.fixture.outbox().isNotEmpty())
  }

  @Test
  fun `a token of another account never reaches Drive`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.userInfoSubject = "subject-B"

    assertEquals(SyncStatus.Failed("identity_mismatch", retryable = false), h.run())
    assertEquals(emptyList(), h.audited.log)
  }

  @Test
  fun `a link of another owner stops before any request`() = withCycle { h ->
    h.links.state.value = DataOutcome.Success(AccountLink.Google(accountOf("subject-B")))

    assertIs<SyncStatus.Failed>(h.run())
    assertEquals(emptyList(), h.audited.log)
    assertEquals(0, h.client.issued)
  }

  @Test
  fun `consent required leaves local data untouched and asks Drive nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    val stamps = h.fixture.stamps()
    val outbox = h.fixture.outbox()
    h.client.queue += GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

    assertEquals(SyncStatus.ConsentRequired, h.run())

    assertEquals(emptyList(), h.audited.log)
    assertEquals(stamps, h.fixture.stamps())
    assertEquals(outbox, h.fixture.outbox())
  }

  @Test
  fun `offline leaves the outbox for the next cycle`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    val outbox = h.fixture.outbox()
    h.audited.failAlways("list", GoogleApiError.Network)

    assertEquals(SyncStatus.Offline, h.run())
    assertEquals(outbox, h.fixture.outbox())

    h.audited.failAlways("list", null)
    assertIs<SyncStatus.UpToDate>(h.run())
  }

  @Test
  fun `drive full is its own status with one attempt and one event`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    val outbox = h.fixture.outbox()
    h.audited.failAlways("create", GoogleApiError.StorageFull)

    val status = h.run()

    assertEquals(SyncStatus.DriveFull, status)
    assertEquals(1, h.audited.count("create"))
    assertEquals(emptyList(), h.backoffPauses)
    assertEquals(SyncPause.DriveFull, h.stateStore.read()?.pause)
    assertEquals(listOf(SyncEventKey.DRIVE_FULL), h.telemetry.events.map { it.key })
    assertEquals(outbox, h.fixture.outbox())
    assertTrue(SyncBreadcrumb.Pause(SyncPause.DriveFull) in h.telemetry.crumbs)

    h.audited.failAlways("create", null)
    h.stateStore.clearPause()
    assertIs<SyncStatus.UpToDate>(h.run())
    assertEquals(1, h.audited.stored.size)
  }

  @Test
  fun `a transient failure backs off three times then fails retryable and keeps the data`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        val outbox = h.fixture.outbox()
        h.audited.failAlways("create", GoogleApiError.Transient)

        val status = h.run()

        assertEquals(SyncStatus.Failed("transient", retryable = true), status)
        assertEquals(4, h.audited.count("create"))
        assertEquals(3, h.backoffPauses.size)
        assertEquals(outbox, h.fixture.outbox())

        h.audited.failAlways("create", null)
        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(1, h.audited.stored.size)
      }

  @Test
  fun `permission and configuration errors are not retried`() = withCycle { h ->
    h.audited.failAlways("list", GoogleApiError.PermissionDenied)
    assertEquals(SyncStatus.Failed("permission_denied", retryable = false), h.run())
    h.audited.failAlways("list", GoogleApiError.Configuration)
    assertEquals(SyncStatus.Failed("configuration", retryable = false), h.run())
    assertEquals(2, h.audited.count("list"))
  }

  @Test
  fun `a 401 refreshes the token once and the cycle goes on`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.failOnce("list", GoogleApiError.Unauthorized)

    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(listOf("secret-token-1"), h.client.invalidated)
    assertEquals(2, h.userInfoCalls)
    assertEquals(3, h.audited.count("list"), "the rejected listing, its retry and the re-list")
  }

  @Test
  fun `a second 401 asks for consent again`() = withCycle { h ->
    h.audited.failAlways("list", GoogleApiError.Unauthorized)

    assertEquals(SyncStatus.ConsentRequired, h.run())
    assertEquals(2, h.audited.count("list"))
  }

  @Test
  fun `an upload whose bytes differ is deleted and reported as a retryable failure`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.corruptNextCreate = true

        val status = h.run()

        assertEquals(SyncStatus.Failed("upload_mismatch", retryable = true), status)
        assertEquals(emptyMap(), h.audited.stored)
        assertEquals(1, h.audited.count("delete"))
        assertNull(h.stateStore.read()?.staged)
        assertTrue(h.fixture.outbox().isNotEmpty())
        assertEquals(
            listOf(SyncEventKey.UPLOAD_VERIFY_FAILED),
            h.telemetry.events.map { it.key },
        )
      }

  @Test
  fun `killing the cycle at any checkpoint leaves a state the next cycle completes`() {
    listOf(SyncCheckpoint.AfterStage, SyncCheckpoint.AfterCreate, SyncCheckpoint.AfterAcknowledge)
        .forEach { point ->
          withCycle { h ->
            h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
            h.atCheckpoint = { if (it == point) throw CancellationException("killed at $it") }

            assertFailsWith<CancellationException>("$point") { h.run() }
            h.atCheckpoint = {}

            assertIs<SyncStatus.UpToDate>(h.run(), "$point")
            assertEquals(1, h.audited.stored.size, "$point")
            assertEquals(emptySet(), h.fixture.outbox(), "$point")
            assertNull(h.stateStore.read()?.staged, "$point")
            assertTrue(h.stateStore.read()?.verifiedBaseFileId != null, "$point")
          }
        }
  }

  @Test
  fun `a kill during the recovery of a kill is recovered too`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.atCheckpoint = { if (it == SyncCheckpoint.AfterCreate) throw CancellationException("one") }
    assertFailsWith<CancellationException> { h.run() }
    h.atCheckpoint = {
      if (it == SyncCheckpoint.AfterAcknowledge) throw CancellationException("two")
    }
    assertFailsWith<CancellationException> { h.run() }
    h.atCheckpoint = {}

    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(1, h.audited.count("create"))
    assertEquals(1, h.audited.stored.size)
  }

  @Test
  fun `a full cycle reports its start and end once each`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))

    h.run()

    assertEquals(
        listOf(
            SyncBreadcrumb.CycleStart,
            SyncBreadcrumb.CycleEnd(SyncStep.VERIFY, SyncOutcome.UP_TO_DATE),
        ),
        h.telemetry.crumbs,
    )
    assertEquals(emptyList(), h.telemetry.events)
    assertTrue("secret-token" !in h.telemetry.text())
    assertTrue("gen-1" !in h.telemetry.text())
  }

  private fun aheadStamp(): String =
      ChangeStamp.of((CYCLE_NOW + 1.hours).toEpochMilliseconds(), 0, OWN_NODE).value

  private fun assertPublishedWithinTolerance(h: CycleHarness, fileId: String) {
    val limit = (CYCLE_NOW + 10.minutes).toEpochMilliseconds()
    h.envelope(fileId).aggregates.forEach {
      assertTrue(ChangeStamp.parse(it.root.updatedAt).epochMillis <= limit, "${it.key}")
    }
    assertTrue(h.envelope(fileId).aggregates.any { it.key.id == "mov-race" })
  }

  private fun assertNoWrites(h: CycleHarness) {
    assertEquals(0, h.audited.count("create"), "create")
    assertEquals(0, h.audited.count("delete"), "delete")
  }

  private suspend fun applyChange(h: CycleHarness, id: String) {
    h.stateStore.stage(StagedFile(id, SyncFileKind.Change, Digests("s", "m", 1)), emptyMap(), null)
    h.stateStore.acknowledgeStaged(h.wall.now())
  }

  private suspend fun seedAppliedChanges(h: CycleHarness, count: Int) {
    (1..count).forEach {
      applyChange(h, "chg-$it")
      h.audited.listedOnly += listedFile("chg-$it", size = 100)
    }
  }

  private suspend fun seedPendingCleanup(h: CycleHarness) {
    val plan = StagedPlan(emptyMap(), emptySet(), setOf("old-1"))
    h.stateStore.stage(
        StagedFile("base-seed", SyncFileKind.Base, Digests("s", "m", 1)),
        emptyMap(),
        plan,
    )
    h.stateStore.acknowledgeStaged(h.wall.now())
  }

  private fun CycleHarness.envelope(id: String): SyncEnvelope {
    val file = audited.stored.getValue(id)
    val expectation = SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, file.properties.sha256)
    return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
  }

  private class RecordingCompaction(
      private val result: SyncStatus = SyncStatus.UpToDate(CYCLE_NOW)
  ) : CompactionHook {
    val calls = mutableListOf<String>()
    val plans = mutableListOf<CompactionPlan>()

    override suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus {
      calls += "cleanUp"
      return SyncStatus.UpToDate(CYCLE_NOW)
    }

    override suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus {
      calls += "compact"
      plans += plan
      return result
    }
  }
}
