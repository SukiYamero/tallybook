package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.dataset.HIGHER_ID
import com.kurobello.tallybook.core.data.dataset.JoinTestBed
import com.kurobello.tallybook.core.data.dataset.LOWER_ID
import com.kurobello.tallybook.core.data.dataset.WINNER_BASE
import com.kurobello.tallybook.core.data.dataset.WINNER_CHANGE
import com.kurobello.tallybook.core.data.dataset.associate
import com.kurobello.tallybook.core.data.dataset.countsOf
import com.kurobello.tallybook.core.data.dataset.fixedId
import com.kurobello.tallybook.core.data.dataset.googleOf
import com.kurobello.tallybook.core.data.dataset.loserRows
import com.kurobello.tallybook.core.data.dataset.publishBase
import com.kurobello.tallybook.core.data.dataset.receiveChange
import com.kurobello.tallybook.core.data.dataset.winnerDataset
import com.kurobello.tallybook.core.data.dataset.winnerWriter
import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.CycleHarness
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncDecodeResult
import com.kurobello.tallybook.core.data.sync.SyncExpectation
import com.kurobello.tallybook.core.data.sync.SyncLocalStoreFixture
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private const val LOSER_BASE = "base-loser"
private const val THIRD_CHANGE = "change-third"
private const val BAD_BASE = "base-bad"
private val FORMER_FILES = setOf(LOSER_BASE, THIRD_CHANGE)

private val LOW =
    object : CompactionTuning {
      override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
      override val forceHashMismatch = false
    }

/**
 * "Use Drive's copy" on a device that converged into the winner dataset and has not published yet:
 * its rows from the former dataset wait in the outbox, its former files are applied (absorbed), and
 * then the winner gets a base this device cannot read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WholeCopyAbsorbedTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()
  private val devices = mutableListOf<CycleHarness>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("choice-absorbed").toFile()
  }

  @AfterTest
  fun tearDown() {
    devices.forEach { runCatching { it.fixture.close() } }
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  @Test
  fun `Drive's copy keeps the rows of the absorbed files and the next compaction verifies`() =
      runTest {
        val remote = AuditedRemote()
        val h = pausedAfterConvergence(remote)
        val rig = Rig(h, directory.resolve("protected")).build(SyncCodec())
        val previewed = assertIs<ChoicePreviewResult.Loaded>(rig.choice.preview()).preview

        assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

        val rows = localRows(h)
        assertTrue(rows.map { it.key }.containsAll(FORMER_ROW_KEYS))
        assertEquals(countsOf(rows), checkNotNull(previewed.drive).counts)
        assertEquals(1, previewed.blocking)
        assertEquals(FORMER_FILES, h.stateStore.appliedFiles().keys.intersect(FORMER_FILES))
        assertEquals(setOf(BAD_BASE), h.stateStore.quarantined().keys)

        h.telemetry.events.clear()
        h.tuning = LOW
        remote.onDelete = { h.auditDelete(it) }
        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertNull(h.stateStore.read()?.pause)
        assertEquals(emptyList(), h.telemetry.events)
        val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertEquals(rows, envelope(h, merged).aggregates.filter { it.stamp != ChangeStamp.SEED })
        assertTrue(FORMER_FILES.all { it in checkNotNull(envelope(h, merged).base).manifest })
        assertTrue(FORMER_FILES.all { it in remote.deleted })
        assertTrue(BAD_BASE in remote.stored && BAD_BASE !in remote.deleted)
        assertDeletesProven(h)

        val other = winnerDevice("b", remote)
        other.stateStore.declineAndResume(setOf(BAD_BASE))
        val received = other.run()
        assertIs<SyncStatus.UpToDate>(received, received.toString())
        assertEquals(rows, localRows(other))
      }

  @Test
  fun `an unreadable absorbed file is declined and the rest of Drive's copy is used`() = runTest {
    val remote = AuditedRemote()
    val h = pausedAfterConvergence(remote)
    val rig = Rig(h, directory.resolve("protected")).build(SyncCodec())
    h.corrupt(LOSER_BASE)

    val previewed = assertIs<ChoicePreviewResult.Loaded>(rig.choice.preview()).preview
    assertEquals(2, previewed.blocking)

    assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

    val rows = localRows(h)
    assertTrue(rows.any { it.key.id == "mov-third" })
    assertTrue(rows.none { it.key.id == "mov-bad" })
    assertEquals(countsOf(rows), checkNotNull(previewed.drive).counts)
    assertEquals(
        mapOf(
            BAD_BASE to QuarantineReason.Declined,
            LOSER_BASE to QuarantineReason.Declined,
        ),
        h.stateStore.quarantined(),
    )
    assertEquals(setOf(THIRD_CHANGE), h.stateStore.appliedFiles().keys.intersect(FORMER_FILES))

    h.telemetry.events.clear()
    h.tuning = LOW
    remote.onDelete = { h.auditDelete(it) }
    val status = h.run()

    assertIs<SyncStatus.UpToDate>(status, status.toString())
    assertNull(h.stateStore.read()?.pause)
    assertEquals(emptyList(), h.telemetry.events)
    assertTrue(THIRD_CHANGE in remote.deleted)
    assertTrue(LOSER_BASE in remote.stored && LOSER_BASE !in remote.deleted)
    assertTrue(BAD_BASE in remote.stored && BAD_BASE !in remote.deleted)
    assertDeletesProven(h)
  }

  @Test
  fun `the replacement forgets every applied file and manifest the copy does not hold`() = runTest {
    val remote = AuditedRemote()
    val h = pausedAfterConvergence(remote)
    h.fixture.database.transaction {
      with(h.stateStore) {
        this@transaction.recordBaseManifest("stale-base", listOf("stale-file"))
        this@transaction.recordApplied(mapOf("stale-file" to SyncFileKind.Change))
      }
    }
    val rig = Rig(h, directory.resolve("protected")).build(SyncCodec())

    assertEquals(ChoiceResult.Done, rig.choice.useDriveCopy())

    assertEquals(emptySet(), h.stateStore.baseManifest("stale-base"))
    assertTrue("stale-file" !in h.stateStore.appliedFiles())
    assertEquals(
        setOf(WINNER_BASE, WINNER_CHANGE) + FORMER_FILES,
        h.stateStore.appliedFiles().keys,
    )
  }

  /**
   * The loser converged into the winner and never published; then the winner's dataset got a base
   * that cannot be read, which paused it for the person's choice.
   */
  private suspend fun TestScope.pausedAfterConvergence(remote: AuditedRemote): CycleHarness {
    winnerWriter(remote).winnerDataset()
    val h = loser("a", remote).convergeAndOpen()
    assertTrue(h.fixture.outbox().isNotEmpty())
    winnerWriter(remote)
        .base(
            BAD_BASE,
            listOf(movimientoAggregate("mov-bad", foreignStamp(70))),
            supersedes = listOf(WINNER_BASE),
        )
    h.corrupt(BAD_BASE)
    assertEquals(SyncStatus.ChoiceRequired, h.run())
    return h
  }

  private fun TestScope.bed(name: String, remote: AuditedRemote): JoinTestBed {
    val files = File(directory, name).also { it.mkdirs() }
    return JoinTestBed(this, files, remote = remote, ids = fixedId(HIGHER_ID)).also(beds::add)
  }

  private suspend fun TestScope.loser(name: String, remote: AuditedRemote): JoinTestBed {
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

  private suspend fun JoinTestBed.convergeAndOpen(): CycleHarness {
    assertNotNull(convergence.converge(LOWER_ID).await())
    fixture.controller.close()
    val winner = googleOf(LOWER_ID)
    val database = SyncLocalStoreFixture(fixture.factory.fileOf(winner), create = false)
    return CycleHarness(database, remote = remote, owner = winner).also(::open)
  }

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

  private fun localRows(h: CycleHarness): List<SyncAggregate> =
      h.fixture.database
          .selectAllAggregates()
          .filter { it.stamp != ChangeStamp.SEED }
          .sortedBy { it.key }

  private fun envelope(h: CycleHarness, id: String): SyncEnvelope {
    val file = h.audited.stored.getValue(id)
    val expectation = SyncExpectation(h.owner.subject, h.owner.id, file.properties.sha256)
    return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
  }

  /** Every delete hit a file in the manifest of a base the deleting device had verified. */
  private fun assertDeletesProven(h: CycleHarness) {
    h.deleteAudit.forEach { audit ->
      if (audit.id == audit.stagedId) return@forEach
      assertTrue(audit.verifiedBase != null, "no verified base when ${audit.id} was deleted")
      assertTrue(
          audit.id in audit.verifiedManifest,
          "${audit.id} is not in the manifest of ${audit.verifiedBase}",
      )
    }
  }
}

/** Rows only the former dataset held, plus the one its extra change added. */
private val FORMER_ROW_KEYS =
    setOf(AggregateKey("movimiento", "mov-third")) +
        loserRows().filter { it.stamp != ChangeStamp.SEED }.map { it.key }
