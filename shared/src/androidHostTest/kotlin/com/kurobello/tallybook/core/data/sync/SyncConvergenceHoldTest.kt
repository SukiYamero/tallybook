package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetConvergenceTrigger
import com.kurobello.tallybook.core.data.dataset.HIGHER_ID
import com.kurobello.tallybook.core.data.dataset.JoinTestBed
import com.kurobello.tallybook.core.data.dataset.LOWER_ID
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.WINNER_BASE
import com.kurobello.tallybook.core.data.dataset.WINNER_CHANGE
import com.kurobello.tallybook.core.data.dataset.associate
import com.kurobello.tallybook.core.data.dataset.damage
import com.kurobello.tallybook.core.data.dataset.fixedId
import com.kurobello.tallybook.core.data.dataset.googleOf
import com.kurobello.tallybook.core.data.dataset.loserRows
import com.kurobello.tallybook.core.data.dataset.newerAppWriter
import com.kurobello.tallybook.core.data.dataset.newerSchemaBase
import com.kurobello.tallybook.core.data.dataset.publishBase
import com.kurobello.tallybook.core.data.dataset.winnerDataset
import com.kurobello.tallybook.core.data.dataset.winnerRows
import com.kurobello.tallybook.core.data.dataset.winnerWriter
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private val LOSER = googleOf(HIGHER_ID)
private val WINNER = googleOf(LOWER_ID)
private val LOWER = checkNotNull(DatasetId.parse("dataset-0"))
private const val LOSER_BASE = "base-loser"
private val WINNER_FILES = setOf(WINNER_BASE, WINNER_CHANGE)
private val INTERIM_ROW = movimientoAggregate("mov-interim", ownStamp(61))

private val LOW =
    object : CompactionTuning {
      override val thresholds = CompactionThresholds(changeCount = 1, minBytes = 0)
      override val forceHashMismatch = false
    }

/**
 * A device whose dataset has the higher ID and cannot converge into the lower one keeps backing up
 * to its own files, and what it publishes meanwhile reaches the lower dataset when the convergence
 * finally works.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncConvergenceHoldTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()
  private val devices = mutableListOf<CycleHarness>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("convergence-hold").toFile()
  }

  @AfterTest
  fun tearDown() {
    devices.forEach { runCatching { it.fixture.close() } }
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  // The cycle over a persisted hold.

  @Test
  fun `a held lower dataset lets the cycle publish its own files and end as blocked`() =
      withCycle { h ->
        h.hold(LOWER)
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)
        h.audited.listedOnly += listedFile("lower-change", dataset = LOWER.value)

        assertEquals(SyncStatus.ConvergenceBlocked, h.run())

        assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds())
        assertEquals(listOf(LOWER), h.convergenceRequests)
        assertEquals(emptyList(), checkNotNull(h.envelope("gen-1").base).manifest)
        assertEquals(0, h.audited.count("download"))
        assertEquals(emptyList(), h.audited.deleted)
        assertNull(h.stateStore.read()?.pause)

        h.fixture.write(movimientoAggregate("mov-2", ownStamp(2)))
        assertEquals(SyncStatus.ConvergenceBlocked, h.run())
        assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), h.audited.createdKinds())
        assertEquals(listOf(LOWER, LOWER), h.convergenceRequests, "It asks again on every cycle")
      }

  @Test
  fun `a held lower dataset that needs a newer app ends the cycle as update required`() =
      withCycle { h ->
        h.hold(LOWER)
        h.newerAppWinners = setOf(LOWER)
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)

        assertEquals(SyncStatus.UpdateRequired, h.run())

        assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds(), "It still backs up")
        assertEquals(listOf(LOWER), h.convergenceRequests)
        assertNull(h.stateStore.read()?.pause, "Nothing is paused: the next edit publishes")

        h.fixture.write(movimientoAggregate("mov-2", ownStamp(2)))
        assertEquals(SyncStatus.UpdateRequired, h.run())
        assertEquals(listOf(SyncFileKind.Base, SyncFileKind.Change), h.audited.createdKinds())
      }

  @Test
  fun `a held lower dataset that needs a newer app does not hide a failed upload`() =
      withCycle { h ->
        h.hold(LOWER)
        h.newerAppWinners = setOf(LOWER)
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)
        h.audited.failAlways("create", GoogleApiError.Transient)

        assertIs<SyncStatus.Failed>(h.run())
      }

  @Test
  fun `a newer app needed by another dataset does not change the blocked status`() =
      withCycle { h ->
        h.hold(LOWER)
        h.newerAppWinners = setOf(HIGHER_ID)
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)

        assertEquals(SyncStatus.ConvergenceBlocked, h.run())
      }

  @Test
  fun `a convergence that failed less than three times still ends the cycle as converging`() =
      withCycle { h ->
        h.stateStore.recordConvergenceBlock(LOWER)
        h.stateStore.recordConvergenceBlock(LOWER)
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)

        assertEquals(SyncStatus.Converging, h.run())

        assertEquals(emptyList(), h.audited.createdKinds())
        assertEquals(listOf("list"), h.audited.log)
      }

  @Test
  fun `a held dataset whose upload fails shows the failure and not the hold`() = withCycle { h ->
    h.hold(LOWER)
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly +=
        listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)
    h.audited.failAlways("create", GoogleApiError.Transient)

    assertIs<SyncStatus.Failed>(h.run())
  }

  @Test
  fun `a compaction of a held dataset never lists, downloads or deletes the lower dataset's files`() =
      withCycle { h ->
        h.hold(LOWER)
        h.realCompaction = true
        h.tuning = LOW
        h.audited.listedOnly +=
            listedFile("lower-base", dataset = LOWER.value, kind = SyncFileKind.Base)
        h.audited.listedOnly += listedFile("lower-change", dataset = LOWER.value)
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        assertEquals(SyncStatus.ConvergenceBlocked, h.run())
        h.fixture.write(movimientoAggregate("mov-2", ownStamp(2)))

        assertEquals(SyncStatus.ConvergenceBlocked, h.run())

        val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertTrue(h.audited.deleted.isNotEmpty(), "The compaction ran")
        val manifest = checkNotNull(h.envelope(merged).base).manifest
        assertTrue((manifest + h.audited.deleted + h.audited.downloaded).none { "lower" in it })
        h.deleteAudit.forEach { assertTrue(it.id in it.verifiedManifest || it.id == it.stagedId) }
      }

  @Test
  fun `a restart shows the hold, unless an edit is waiting to be backed up`() = withCycle { h ->
    h.stateStore.recordConvergenceBlock(LOWER)
    h.stateStore.recordConvergenceBlock(LOWER)
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    assertIs<SyncStatus.UpToDate>(h.run().also { h.audited.listedOnly.clear() })
    assertIs<SyncStatus.UpToDate>(statusAfterRestart(h, outbox = 0))

    h.stateStore.recordConvergenceBlock(LOWER)

    assertEquals(SyncStatus.ConvergenceBlocked, statusAfterRestart(h, outbox = 0))
    assertEquals(SyncStatus.Pending, statusAfterRestart(h, outbox = 1))
  }

  // The loser, its convergence and its published files, end to end.

  @Test
  fun `while the winner is unreadable the loser publishes and compacts only its own files`() =
      runTest {
        val remote = AuditedRemote()
        val bed = heldLoser("a", remote).bed
        val h = bed.openCycle()
        h.tuning = LOW
        h.fixture.write(INTERIM_ROW)
        val attempts = remote.downloaded.size

        val status = h.run()

        assertEquals(SyncStatus.ConvergenceBlocked, status)
        assertEquals(listOf(LOWER_ID), h.convergenceRequests)
        val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertTrue(WINNER_FILES.all { it in remote.stored.keys })
        assertTrue(remote.deleted.isNotEmpty() && remote.deleted.none { it in WINNER_FILES })
        assertTrue(remote.downloaded.drop(attempts).none { it in WINNER_FILES })
        assertTrue(manifestOf(h, merged).none { it in WINNER_FILES })
        assertDeletesProven(h)
        assertTrue(INTERIM_ROW.key in contentOf(h, merged).map { it.key })
      }

  @Test
  fun `a new process shows the block until its convergence attempt learns that a newer app is needed`() =
      runTest {
        val remote = AuditedRemote()
        newerAppWriter(remote, LOWER_ID, LOSER.subject).newerSchemaBase(WINNER_BASE, winnerRows())
        val bed = bed("newer-app", remote)
        bed.associate(loserRows())
        bed.publishBase(LOSER_BASE)
        assertEquals(false, bed.convergence.converge(LOWER_ID).await())
        assertEquals(LOWER_ID, bed.convergence.newerApp.winner())

        val fresh = bed.restart().also(beds::add)
        fresh.start()
        assertEquals(null, fresh.convergence.newerApp.winner(), "A process remembers nothing")
        val foreground = AppForeground()
        val trigger =
            DatasetConvergenceTrigger(
                converge = fresh.convergence::converge,
                foreground = foreground,
                scope = backgroundScope,
                newerApp = fresh.convergence.newerApp::winner,
            )
        fresh.fixture.controller.close()
        val before = fresh.openCycle().apply { convergenceCheck = trigger }
        assertEquals(SyncStatus.ConvergenceBlocked, before.run())
        before.fixture.close()
        devices.remove(before)

        fresh.fixture.controller.open(LOSER)
        foreground.set(true)
        runCurrent()
        while (fresh.convergence.newerApp.winner() != LOWER_ID) {
          advanceUntilIdle()
          withContext(Dispatchers.Default) { delay(10) }
        }
        fresh.fixture.controller.close()
        val after = fresh.openCycle().apply { convergenceCheck = trigger }

        assertEquals(SyncStatus.UpdateRequired, after.run())
        assertEquals(listOf(LOWER_ID), before.convergenceRequests)
        assertEquals(listOf(LOWER_ID), after.convergenceRequests)
        assertNull(after.stateStore.read()?.pause, "Nothing is paused: it keeps publishing")
      }

  @Test
  fun `when the winner becomes readable every row published meanwhile reaches it and is cleaned up`() =
      runTest {
        val remote = AuditedRemote()
        val held = heldLoser("a", remote)
        val bed = held.bed
        val interim = bed.publishInterim()
        remote.stored[WINNER_BASE] = held.original

        val winner = bed.convergeAgain()

        assertConverged(bed, winner, interim)
        val w = winner.openCycle()
        assertIs<SyncStatus.UpToDate>(w.run())
        val merged = checkNotNull(w.stateStore.read()?.verifiedBaseFileId)
        assertEquals(setOf(WINNER_BASE, merged), remote.stored.keys)
        assertTrue((interim.files + LOSER_BASE).all { it in remote.deleted })
        assertTrue((interim.files + LOSER_BASE).all { it in manifestOf(w, merged) })
        assertTrue(INTERIM_ROW.key in contentOf(w, merged).map { it.key })
        assertDeletesProven(w)
      }

  @Test
  fun `a kill at any step of the convergence after an interim publish loses nothing`() {
    for (step in 21..27) {
      runTest {
        val remote = AuditedRemote()
        val held = heldLoser("kill-$step", remote)
        val bed = held.bed
        val interim = bed.publishInterim()
        remote.stored[WINNER_BASE] = held.original

        val live = bed.restart().also(beds::add)
        live.start()
        assertEquals(LOSER, live.fixture.openDataset(), "Step $step")
        live.killAt(step)
        live.convergence.converge(LOWER_ID).await()
        val killed = checkNotNull(live.killed)
        live.fixture.controller.close()

        val after = live.restart(killed.files, killed.record).also(beds::add)
        after.start()
        if (after.fixture.openDataset() == LOSER) {
          assertEquals(true, after.convergence.converge(LOWER_ID).await(), "Step $step")
        }

        assertConverged(after, after, interim, "Step $step")
        val w = after.openCycle()
        assertIs<SyncStatus.UpToDate>(w.run(), "Step $step")
        assertTrue((interim.files + LOSER_BASE).all { it in remote.deleted }, "Step $step")
        assertDeletesProven(w)
        assertTrue(INTERIM_ROW.key in localRows(w).map { it.key }, "Step $step")
      }
    }
  }

  // Helpers.

  private class Interim(val files: Set<String>)

  private class Held(val bed: JoinTestBed, val original: StoredFile)

  private fun statusAfterRestart(h: CycleHarness, outbox: Int): SyncStatus {
    val state = checkNotNull(h.stateStore.current())
    return SyncSnapshot(state, outbox).initialStatus(Instant.fromEpochMilliseconds(0))
  }

  private suspend fun CycleHarness.hold(winner: DatasetId) {
    repeat(ConvergenceBlock.HOLD_STREAK) { stateStore.recordConvergenceBlock(winner) }
  }

  private fun TestScope.bed(name: String, remote: AuditedRemote): JoinTestBed {
    val files = File(directory, name).also { it.mkdirs() }
    return JoinTestBed(this, files, remote = remote, ids = fixedId(HIGHER_ID)).also(beds::add)
  }

  /**
   * A device on the higher dataset, whose lower dataset has a damaged base: its convergence failed
   * for the third time and it is held, with its controller closed so a cycle can open the file.
   */
  private suspend fun TestScope.heldLoser(name: String, remote: AuditedRemote): Held {
    winnerWriter(remote).winnerDataset()
    val bed = bed(name, remote)
    bed.associate(loserRows())
    bed.publishBase(LOSER_BASE)
    val original = remote.damage(WINNER_BASE)
    assertNull(bed.convergence.converge(LOWER_ID).await())
    repeat(2) {
      assertIs<TransitionState.Failed>(bed.transitions.state.value).retry()
      bed.transitions.state.first { it !is TransitionState.Working }
    }
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    bed.fixture.controller.close()
    return Held(bed, original)
  }

  /** The held loser publishes one change while the winner stays unreadable. */
  private suspend fun JoinTestBed.publishInterim(): Interim {
    val h = openCycle()
    h.fixture.write(INTERIM_ROW)
    assertEquals(SyncStatus.ConvergenceBlocked, h.run())
    h.fixture.close()
    devices.remove(h)
    val created = remote.createdLog.map { it.first }.toSet()
    assertEquals(1, created.size)
    return Interim(created)
  }

  private suspend fun JoinTestBed.convergeAgain(): JoinTestBed {
    val restarted = restart().also(beds::add)
    restarted.start()
    assertEquals(true, restarted.convergence.converge(LOWER_ID).await())
    return restarted
  }

  private suspend fun JoinTestBed.openCycle(): CycleHarness {
    val dataset = checkNotNull(record).dataset
    val fixture = SyncLocalStoreFixture(this.fixture.factory.fileOf(dataset), create = false)
    return CycleHarness(fixture, remote = remote, owner = dataset).also {
      it.realCompaction = true
      devices += it
    }
  }

  private fun assertConverged(
      bed: JoinTestBed,
      winnerBed: JoinTestBed,
      interim: Interim,
      at: String = "",
  ) {
    assertEquals(WINNER, winnerBed.fixture.openDataset(), at)
    assertEquals(listOf(LOWER_ID.value), bed.googleFiles(), at)
    val rows = winnerBed.rowsOf(WINNER).map { it.key }
    assertTrue(INTERIM_ROW.key in rows, "The interim row reached the winner $at")
    assertTrue(loserRows().filter { it.stamp != ChangeStamp.SEED }.all { it.key in rows }, at)
    val applied =
        winnerBed.withDatabase(WINNER) { SyncStateStore(it, Dispatchers.Unconfined).appliedFiles() }
    assertTrue((interim.files + LOSER_BASE).all { it in applied }, "Absorbed $at")
    val state = winnerBed.syncState(WINNER)
    assertEquals(AssociationState.Ready, state?.association, at)
  }

  private fun manifestOf(h: CycleHarness, id: String): Set<String> =
      checkNotNull(h.envelope(id).base).manifest.toSet()

  private fun contentOf(h: CycleHarness, id: String): List<SyncAggregate> =
      h.envelope(id).aggregates

  private fun localRows(h: CycleHarness): List<SyncAggregate> =
      h.fixture.database.selectAllAggregates().filter { it.stamp != ChangeStamp.SEED }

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

  private fun CycleHarness.envelope(id: String): SyncEnvelope {
    val file = audited.stored.getValue(id)
    val expectation = SyncExpectation(owner.subject, owner.id, file.properties.sha256)
    return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
  }
}
