package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.dataset.HIGHER_ID
import com.kurobello.tallybook.core.data.dataset.JoinTestBed
import com.kurobello.tallybook.core.data.dataset.LOWER_ID
import com.kurobello.tallybook.core.data.dataset.WINNER_BASE
import com.kurobello.tallybook.core.data.dataset.WINNER_CHANGE
import com.kurobello.tallybook.core.data.dataset.associate
import com.kurobello.tallybook.core.data.dataset.fixedId
import com.kurobello.tallybook.core.data.dataset.googleOf
import com.kurobello.tallybook.core.data.dataset.listedFiles
import com.kurobello.tallybook.core.data.dataset.loserRows
import com.kurobello.tallybook.core.data.dataset.publishBase
import com.kurobello.tallybook.core.data.dataset.receiveChange
import com.kurobello.tallybook.core.data.dataset.winnerDataset
import com.kurobello.tallybook.core.data.dataset.winnerRows
import com.kurobello.tallybook.core.data.dataset.winnerWriter
import com.kurobello.tallybook.core.data.sync.debug.InspectedInstallation
import com.kurobello.tallybook.core.data.sync.debug.InspectedOwner
import com.kurobello.tallybook.core.data.sync.debug.InspectedRole
import com.kurobello.tallybook.core.data.sync.debug.InspectedState
import com.kurobello.tallybook.core.data.sync.debug.inspectListing
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private const val LOSER_BASE = "base-loser"
private const val THIRD_CHANGE = "change-third"
private val FORMER_FILES = setOf(LOSER_BASE, THIRD_CHANGE)

private val LOW =
    object : CompactionTuning {
      override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
      override val forceHashMismatch = false
    }

/**
 * The former dataset's files after a convergence: they are absorbed into the winner's next
 * compaction manifest and deleted by its cleanup, once the base that holds their rows is verified.
 * Each test converges a real loser device (the P2 fixture of the dataset tests), then runs the
 * production sync cycle over the winner database it left, against a fake Drive that audits every
 * delete.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncFormerDatasetCleanupTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()
  private val devices = mutableListOf<CycleHarness>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("former-cleanup").toFile()
  }

  @AfterTest
  fun tearDown() {
    devices.forEach { runCatching { it.fixture.close() } }
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `the first compaction after a convergence deletes the former files and the winner's own`() =
      runTest {
        val remote = AuditedRemote()
        winnerWriter(remote).winnerDataset()
        val h = loser("a", remote).convergeAndOpen()
        h.cycle()
        assertFormerFilesAreAbsorbed(h)

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        val merged = verified(h)
        val own = remote.createdLog.single { it.second == SyncFileKind.Change }.first
        assertEquals(setOf(WINNER_BASE, merged), remote.stored.keys)
        assertEquals(
            setOf(WINNER_CHANGE, own) + FORMER_FILES,
            remote.deleted.toSet(),
            "Only the winner's base, its protection, survives with the new base",
        )
        assertEquals(
            setOf(WINNER_BASE, WINNER_CHANGE, own) + FORMER_FILES,
            manifestOf(h, merged),
        )
        assertEquals(setOf(WINNER_BASE), supersedesOf(h, merged))
        assertEquals(localRows(h), contentOf(h, merged))
        val expectedKeys =
            (winnerRows() + loserRows().filter { it.stamp != ChangeStamp.SEED })
                .map { it.key }
                .toSet() +
                movimientoAggregate("mov-third", foreignStamp(45)).key +
                movimientoAggregate("mov-change", foreignStamp(30)).key
        assertTrue(expectedKeys.all { key -> contentOf(h, merged).any { it.key == key } })
        assertEquals(emptyList(), h.telemetry.events)
        assertTrue(SyncBreadcrumb.CompactionStart(5) in h.telemetry.crumbs)
        assertTrue(listOf(LOSER_BASE, HIGHER_ID.value).none { it in h.telemetry.text() })
        assertEquals(emptySet(), h.stateStore.cleanupIds())
        assertEquals(CompactionPhase.None, h.stateStore.read()?.compactionPhase)
        assertDeletesProven(h)

        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(setOf(WINNER_BASE, merged), remote.stored.keys)
      }

  @Test
  fun `a base that fails the hash check leaves every former file on Drive`() = runTest {
    val remote = AuditedRemote()
    winnerWriter(remote).winnerDataset()
    val h = loser("a", remote).convergeAndOpen()
    ForeignWriter(remote, SyncCodec(), HIGHER_ID, TEST_GOOGLE_ACCOUNT.subject, OWN_NODE)
        .base(
            LOSER_BASE,
            listOf(movimientoAggregate("mov-ghost", foreignStamp(80))),
            manifest = emptyList(),
        )

    val status = h.run()

    assertEquals(SyncStatus.CouldNotVerify, status)
    assertEquals(SyncPause.CouldNotVerify, h.stateStore.read()?.pause)
    assertEquals(emptyList(), remote.deleted)
    assertTrue(remote.stored.keys.containsAll(FORMER_FILES + WINNER_BASE + WINNER_CHANGE))
    assertEquals(listOf(SyncFileKind.Change), remote.createdLog.map { it.second })
    val event = h.telemetry.events.single { it.key == SyncEventKey.HASH_MISMATCH }
    assertTrue(LOSER_BASE !in "$event ${event.tags()}")
  }

  @Test
  fun `a former file that is gone at download time ends the compaction quietly and the next cycle goes on`() =
      runTest {
        val remote = AuditedRemote()
        winnerWriter(remote).winnerDataset()
        val h = loser("a", remote).convergeAndOpen()
        remote.onDownload = { if (it == LOSER_BASE) remote.stored.remove(it) }

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(emptyList(), remote.deleted)
        assertEquals(
            listOf(SyncReasonCode.DOWNLOAD_MISSING),
            h.telemetry.events
                .filter { it.key == SyncEventKey.COMPACTION_ABORTED }
                .map { it.reason },
        )
        assertEquals(emptySet(), h.stateStore.cleanupIds())
        remote.onDownload = {}

        assertIs<SyncStatus.UpToDate>(h.run())

        val merged = verified(h)
        assertTrue(THIRD_CHANGE in manifestOf(h, merged) && LOSER_BASE !in manifestOf(h, merged))
        assertTrue(THIRD_CHANGE in remote.deleted && LOSER_BASE !in remote.deleted)
        assertEquals(setOf(WINNER_BASE, merged), remote.stored.keys)
        assertDeletesProven(h)
      }

  @Test
  fun `a kill at every checkpoint of that compaction resumes the cleanup and deletes nothing early`() {
    val kills =
        listOf(
            SyncCheckpoint.AfterStage to 1,
            SyncCheckpoint.AfterCreate to 1,
            SyncCheckpoint.AfterAcknowledge to 1,
            SyncCheckpoint.AfterStage to 2,
            SyncCheckpoint.AfterCreate to 2,
            SyncCheckpoint.AfterAcknowledge to 2,
            SyncCheckpoint.AfterCleanupDelete to 1,
            SyncCheckpoint.AfterCleanupDelete to 4,
        )
    kills.forEachIndexed { index, (point, nth) ->
      runTest {
        val remote = AuditedRemote()
        winnerWriter(remote).winnerDataset()
        val h = loser("kill-$index", remote).convergeAndOpen()
        var reached = 0
        h.atCheckpoint = {
          if (it == point && ++reached == nth) throw CancellationException("killed at $it")
        }

        assertFailsWith<CancellationException>("$point $nth") { h.run() }

        val baseAcknowledged =
            point == SyncCheckpoint.AfterCleanupDelete ||
                (point == SyncCheckpoint.AfterAcknowledge && nth == 2)
        if (!baseAcknowledged) {
          assertEquals(emptyList(), remote.deleted, "nothing deleted before the ack $point $nth")
        }
        assertDeletesProven(h)
        h.atCheckpoint = {}

        assertIs<SyncStatus.UpToDate>(h.run(), "$point $nth")
        assertIs<SyncStatus.UpToDate>(h.run(), "$point $nth")

        val merged = verified(h)
        assertEquals(setOf(WINNER_BASE, merged), remote.stored.keys, "$point $nth")
        assertTrue(FORMER_FILES.all { it in remote.deleted }, "$point $nth")
        assertEquals(emptySet(), h.stateStore.cleanupIds(), "$point $nth")
        assertEquals(CompactionPhase.None, h.stateStore.read()?.compactionPhase, "$point $nth")
        assertNull(h.stateStore.read()?.staged, "$point $nth")
        assertDeletesProven(h)
        assertEquals(localRows(h), contentOf(h, merged), "$point $nth")
      }
    }
  }

  @Test
  fun `a device on the winner that has not applied the former files never lists or deletes them`() =
      runTest {
        val remote = AuditedRemote()
        winnerWriter(remote).winnerDataset()
        loser("a", remote)
        val h = winnerDevice("b", remote)
        h.tuning = LOW

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        val ready = assertIs<ListingDecision.Ready>(h.decision())
        assertEquals(emptyList(), ready.absorbed)
        assertEquals(emptyList(), h.convergenceRequests)
        assertTrue(remote.deleted.none { it in FORMER_FILES })
        assertTrue(remote.downloaded.none { it in FORMER_FILES })
        val merged = verified(h)
        assertTrue(manifestOf(h, merged).none { it in FORMER_FILES })
        assertTrue(remote.stored.keys.containsAll(FORMER_FILES))
        assertDeletesProven(h)
      }

  @Test
  fun `a winner that applied the converger's base deletes the former files through a verified fold`() =
      runTest {
        val remote = AuditedRemote()
        winnerWriter(remote).winnerDataset()
        val loser = loser("a", remote)
        val b = winnerDevice("b", remote)
        assertIs<SyncStatus.UpToDate>(b.run())
        val a = loser.convergeAndOpen()
        var running = a
        remote.onDelete = { running.auditDelete(it) }
        a.atCheckpoint = { point ->
          if (point == SyncCheckpoint.AfterAcknowledge && a.stateStore.cleanupIds().isNotEmpty()) {
            throw CancellationException("killed before the first delete")
          }
        }
        assertFailsWith<CancellationException> { a.run() }
        a.atCheckpoint = {}
        val converged = verified(a)
        assertTrue(remote.deleted.isEmpty() && remote.stored.keys.containsAll(FORMER_FILES))

        running = b
        b.cycle()
        val before = assertIs<ListingDecision.Ready>(b.decision())
        assertEquals(emptyList(), before.absorbed)
        val status = b.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(emptyList(), b.telemetry.events)
        assertTrue(FORMER_FILES.all { b.stateStore.appliedFiles().containsKey(it) })
        assertTrue(FORMER_FILES.all { it in b.audited.downloaded })
        val winnerBase = verified(b)
        assertEquals(setOf(converged), supersedesOf(b, winnerBase))
        assertTrue(FORMER_FILES.all { it in manifestOf(b, winnerBase) })
        assertTrue(FORMER_FILES.all { it in remote.deleted })
        assertEquals(setOf(converged, winnerBase), remote.stored.keys)
        assertEquals(localRows(b), contentOf(b, winnerBase))
        assertDeletesProven(b)

        running = a
        remote.failAlways("delete", GoogleApiError.NotFound)
        val resumed = a.run()
        remote.failAlways("delete", null)

        assertIs<SyncStatus.UpToDate>(resumed, resumed.toString())
        assertEquals(emptySet(), a.stateStore.cleanupIds())
        assertEquals(emptyList(), a.telemetry.events)
        assertEquals(setOf(converged, winnerBase), remote.stored.keys)
        assertEquals(localRows(a), localRows(b))
        assertDeletesProven(a)
      }

  @Test
  fun `two devices converging from the same former dataset both delete and the second gets 404`() =
      runTest {
        val remote = AuditedRemote()
        winnerWriter(remote).winnerDataset()
        val first = loser("a", remote)
        val second = loser("a2", remote, cloneOf = first)
        val a = first.convergeAndOpen()
        val a2 = second.convergeAndOpen()
        var running = a
        remote.onDelete = { running.auditDelete(it) }
        a.atCheckpoint = { point ->
          if (point == SyncCheckpoint.AfterAcknowledge && a.stateStore.cleanupIds().isNotEmpty()) {
            throw CancellationException("killed before the first delete")
          }
        }
        assertFailsWith<CancellationException> { a.run() }
        a.atCheckpoint = {}
        val firstBase = verified(a)

        running = a2
        val secondStatus = a2.run()

        assertIs<SyncStatus.UpToDate>(secondStatus, secondStatus.toString())
        assertTrue(FORMER_FILES.all { it in remote.deleted })
        assertEquals(emptyList(), a2.telemetry.events)
        assertDeletesProven(a2)
        val deletesByA2 = remote.count("delete")

        running = a
        remote.failAlways("delete", GoogleApiError.NotFound)
        val firstStatus = a.run()
        remote.failAlways("delete", null)

        assertIs<SyncStatus.UpToDate>(firstStatus, firstStatus.toString())
        assertTrue(remote.count("delete") > deletesByA2, "The first device still tried to delete")
        assertEquals(emptySet(), a.stateStore.cleanupIds())
        assertEquals(emptyList(), a.telemetry.events)
        assertEquals(setOf(firstBase, verified(a2)), remote.stored.keys)
        assertAll(a, a2)
      }

  @Test
  fun `an applied file of another dataset whose rows are not held is never deleted`() = runTest {
    val remote = AuditedRemote()
    val h = winnerDevice("b", remote)
    winnerWriter(remote).winnerDataset()
    assertIs<SyncStatus.UpToDate>(h.run())
    val hand =
        ForeignWriter(remote, SyncCodec(), HIGHER_ID, TEST_GOOGLE_ACCOUNT.subject, FOREIGN_NODE)
            .change("hand", movimientoAggregate("mov-not-held", foreignStamp(90)))
    markApplied(h, hand.fileId)
    h.tuning = LOW

    val status = h.run()

    assertEquals(SyncStatus.CouldNotVerify, status)
    assertEquals(emptyList(), remote.deleted)
    assertTrue("hand" in remote.stored)
  }

  @Test
  fun `an applied file of another dataset whose rows are held is deleted only through the verified base`() =
      runTest {
        val remote = AuditedRemote()
        val h = winnerDevice("b", remote)
        winnerWriter(remote).winnerDataset()
        assertIs<SyncStatus.UpToDate>(h.run())
        val held = movimientoAggregate("mov-held", foreignStamp(91))
        h.fixture.write(held)
        h.fixture.clearOutbox()
        ForeignWriter(remote, SyncCodec(), HIGHER_ID, TEST_GOOGLE_ACCOUNT.subject, FOREIGN_NODE)
            .change("hand", held)
        markApplied(h, "hand")
        h.tuning = LOW

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        val merged = verified(h)
        assertTrue("hand" in manifestOf(h, merged))
        assertTrue("hand" in remote.deleted)
        assertTrue(h.audited.downloaded.indexOf("hand") >= 0)
        assertDeletesProven(h)
      }

  // Helpers.

  private fun TestScope.bed(name: String, remote: AuditedRemote): JoinTestBed {
    val files = File(directory, name).also { it.mkdirs() }
    return JoinTestBed(this, files, remote = remote, ids = fixedId(HIGHER_ID)).also(beds::add)
  }

  /**
   * A device whose dataset `X` has the higher ID: its rows, a change another device of `X` sent it
   * and its first base are on Drive. [cloneOf] is a second device holding the same `X` state.
   */
  private suspend fun TestScope.loser(
      name: String,
      remote: AuditedRemote,
      cloneOf: JoinTestBed? = null,
  ): JoinTestBed {
    if (cloneOf != null) {
      val files = File(directory, name)
      cloneOf.directory.copyRecursively(files)
      val clone = JoinTestBed(this, files, cloneOf.record, remote, ids = fixedId(HIGHER_ID))
      beds += clone
      clone.start()
      return clone
    }
    val bed = bed(name, remote)
    bed.associate(loserRows())
    bed.receiveChange(
        THIRD_CHANGE,
        FOREIGN_NODE,
        movimientoAggregate("mov-third", foreignStamp(45)),
    )
    bed.publishBase(LOSER_BASE)
    return bed
  }

  /** Converges the loser into the lower dataset and opens the sync cycle over its database. */
  private suspend fun JoinTestBed.convergeAndOpen(): CycleHarness {
    assertNotNull(convergence.converge(LOWER_ID).await())
    fixture.controller.close()
    val winner = googleOf(LOWER_ID)
    val database = SyncLocalStoreFixture(fixture.factory.fileOf(winner), create = false)
    return CycleHarness(database, remote = remote, owner = winner).also(::open)
  }

  /** A device that joined the winner dataset: it holds none of `X`. */
  private suspend fun winnerDevice(name: String, remote: AuditedRemote): CycleHarness {
    val file = File(directory, "$name.db")
    val harness =
        CycleHarness(SyncLocalStoreFixture(file), remote = remote, owner = googleOf(LOWER_ID))
    harness.associate()
    return open(harness)
  }

  private fun open(harness: CycleHarness): CycleHarness {
    harness.realCompaction = true
    devices += harness
    return harness
  }

  private suspend fun markApplied(h: CycleHarness, id: String) {
    h.fixture.database.transaction {
      with(h.stateStore) { this@transaction.recordApplied(mapOf(id to SyncFileKind.Change)) }
    }
  }

  private suspend fun assertFormerFilesAreAbsorbed(h: CycleHarness) {
    val decision = assertIs<ListingDecision.Ready>(h.decision())
    assertEquals(FORMER_FILES, decision.absorbed.map { it.fileId }.toSet())
    val inspection =
        inspectListing(
            Listing(h.audited.listedFiles(), h.audited.serverTime),
            InspectedInstallation(h.owner.id, OWN_NODE),
            decision,
            h.stateStore.appliedFiles().keys,
            h.stateStore.quarantined(),
        )
    assertEquals(2, inspection.absorbedFiles)
    inspection.files
        .filter { it.role == InspectedRole.Absorbed }
        .forEach {
          assertEquals(InspectedOwner.Other, it.owner)
          assertEquals(InspectedState.Applied, it.state)
        }
  }

  private fun assertAll(vararg devices: CycleHarness) {
    devices.forEach { assertDeletesProven(it) }
    assertEquals(localRows(devices.first()), localRows(devices.last()))
  }

  private suspend fun verified(h: CycleHarness): String =
      checkNotNull(h.stateStore.read()?.verifiedBaseFileId)

  private fun manifestOf(h: CycleHarness, id: String): Set<String> =
      checkNotNull(envelope(h, id).base).manifest.toSet()

  private fun supersedesOf(h: CycleHarness, id: String): Set<String> =
      checkNotNull(envelope(h, id).base).supersedes.toSet()

  private fun contentOf(h: CycleHarness, id: String): List<SyncAggregate> =
      envelope(h, id).aggregates

  private fun localRows(h: CycleHarness): List<SyncAggregate> =
      h.fixture.database
          .selectAllAggregates()
          .filter { it.stamp != ChangeStamp.SEED }
          .sortedBy { it.key }

  /** Every delete hit a file in the manifest of a base the deleting device had verified. */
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

  private fun envelope(h: CycleHarness, id: String): SyncEnvelope {
    val file = h.audited.stored.getValue(id)
    val expectation = SyncExpectation(h.owner.subject, h.owner.id, file.properties.sha256)
    return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
  }
}
