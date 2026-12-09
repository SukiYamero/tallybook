package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.listedFile
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.network.google.GoogleApiError
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val GUEST_ROWS =
    GUEST_SEED_ROWS +
        GUEST_USER_ROWS +
        movimientoAggregate("mov-secret", ownStamp(9), descripcion = "secret-note")
private const val MARKER = "mov-stale-marker"

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetJoinFailureTest {
  private lateinit var directory: File
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("join-failure").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach { runCatching { it.fixture.close() } }
    directory.deleteRecursively()
  }

  // Failure injection at each step of the join.

  @Test
  fun `a failure after step 11 leaves the guest intact`() = runTest { assertFailsBeforeRetain(11) }

  @Test
  fun `a failure after step 12 leaves the guest intact`() = runTest { assertFailsBeforeRetain(12) }

  @Test
  fun `a failure after step 13 leaves the guest intact`() = runTest { assertFailsBeforeRetain(13) }

  @Test
  fun `a failure after step 14 leaves the guest intact`() = runTest { assertFailsBeforeRetain(14) }

  @Test
  fun `a failure after step 15 leaves the guest intact`() = runTest { assertFailsBeforeRetain(15) }

  @Test
  fun `a failure after step 16 keeps the dataset, which opens and publishes after a restart`() =
      runTest {
        assertFailsAfterRetain(16)
      }

  @Test
  fun `a failure after step 17 keeps the dataset, which opens and publishes after a restart`() =
      runTest {
        assertFailsAfterRetain(17)
      }

  @Test
  fun `a retry after step 16 opens the dataset the record names`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    var fail = true
    bed.harness.atCheckpoint = {
      if (it == SyncCheckpoint.AssociationStep(16) && fail) {
        fail = false
        error("killed after step 16")
      }
    }
    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertIs<TransitionState.Failed>(bed.transitions.state.value).retry()
    runCurrent()

    assertEquals(DRIVE_DATASET, bed.fixture.openDataset())
    assertEquals(1, bed.googleFiles().size)
    assertEquals(guest, bed.harness.guestRows())
    assertEquals(RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = true), bed.record)
  }

  @Test
  fun `a kill while the dataset is building is cleaned up at the next start`() = runTest {
    for (step in listOf(12, 13, 14)) {
      val bed = bed(File(directory, "kill-$step")).apply { drive.standardDataset() }
      val guest = bed.guest(GUEST_ROWS)
      bed.killAt(step)
      assertNull(bed.association.join(DRIVE_DATASET.id).await())
      val killed = checkNotNull(bed.killed)
      assertEquals(1, bed.googleFiles(killed.files).size, "Step $step left no building file")
      bed.fixture.controller.close()

      val restarted = bed.restart(killed.files, killed.record).also(beds::add)
      restarted.start()

      assertEquals(Dataset.Guest, restarted.fixture.openDataset())
      assertEquals(emptyList(), restarted.googleFiles())
      assertNull(restarted.record)
      assertEquals(guest, restarted.harness.guestRows())
      assertEquals(0, restarted.orphanReports.reports.size)
      restarted.fixture.controller.close()
    }
  }

  @Test
  fun `a stale building file of a killed attempt is replaced by the next join`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    bed.killAt(14)
    assertNull(bed.association.join(DRIVE_DATASET.id).await())
    val killed = checkNotNull(bed.killed)
    bed.fixture.controller.close()
    val restarted = bed.restart(killed.files, killed.record).also(beds::add)
    restarted.fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    assertTrue(
        restarted.withDatabase(DRIVE_DATASET, killed.files) {
          SyncStateStore(it, Dispatchers.Unconfined).appliedFiles().isNotEmpty()
        },
        "The killed attempt had applied files",
    )

    assertNotNull(restarted.association.join(DRIVE_DATASET.id).await())

    assertEquals(DRIVE_DATASET, restarted.fixture.openDataset())
    assertEquals(1, restarted.googleFiles(killed.files).size)
    assertEquals(AssociationState.Ready, restarted.syncState(DRIVE_DATASET)?.association)
    assertEquals(guest, restarted.harness.guestRows())
    assertEquals(
        RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = true),
        restarted.record,
    )
  }

  @Test
  fun `a retry adopts the ready build a kill left before the record was written`() = runTest {
    val (restarted, killed) = killedAfterReady(GUEST_ROWS)
    val built = restarted.rowsOf(DRIVE_DATASET, killed.files)

    restarted.start()

    assertEquals(Dataset.Guest, restarted.fixture.openDataset())
    assertEquals(1, restarted.orphanReports.reports.size)
    assertNull(restarted.record)
    assertTrue(restarted.association.join(DRIVE_DATASET.id).await() != null)

    assertEquals(DRIVE_DATASET, restarted.fixture.openDataset())
    assertEquals(
        listOf(DRIVE_DATASET),
        restarted.fixture.bootstrapped.filter { it != Dataset.Guest },
    )
    assertEquals(listOf(11, 16, 17), restarted.reachedSteps)
    assertEquals(1, restarted.googleFiles(killed.files).size)
    assertTrue(restarted.fixture.factory.deleted.isEmpty())
    assertEquals(built, restarted.rowsOf(DRIVE_DATASET, killed.files))
    assertEquals(RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = true), restarted.record)
    assertTrue(restarted.publishPending().any { it.key.id == "mov-1" })
  }

  @Test
  fun `a guest edited after the kill is kept by the erase check once the build is adopted`() =
      runTest {
        val (restarted, killed) = killedAfterReady(GUEST_ROWS)
        restarted.harness.seedGuest(listOf(movimientoAggregate("mov-after", ownStamp(500))))

        assertTrue(restarted.association.join(DRIVE_DATASET.id).await() != null)
        restarted.publishPending()
        restarted.eraser.eraseIfBackedUp()

        assertTrue(restarted.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(
            RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = false),
            restarted.record,
        )
        assertFalse(restarted.rowsOf(DRIVE_DATASET, killed.files).any { it.key.id == "mov-after" })
        assertTrue(
            restarted.failures.failures.any { it.first == DataOperation.DATASET_ERASE_GUEST }
        )
      }

  @Test
  fun `the claim of an adopted build follows the guest now, not the killed attempt`() = runTest {
    val (emptied, _) = killedAfterReady(GUEST_ROWS)
    emptied.fixture.factory.fileOf(Dataset.Guest).delete()
    emptied.harness.seedGuest(GUEST_SEED_ROWS)

    assertTrue(emptied.association.join(DRIVE_DATASET.id).await() != null)

    assertEquals(RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = false), emptied.record)
    emptied.fixture.controller.close()

    val (filled, _) = killedAfterReady(GUEST_SEED_ROWS, File(directory, "filled"))
    filled.harness.seedGuest(GUEST_USER_ROWS)

    assertTrue(filled.association.join(DRIVE_DATASET.id).await() != null)

    assertEquals(RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = true), filled.record)
  }

  @Test
  fun `a ready build is not adopted when Drive now names another dataset`() = runTest {
    val (restarted, killed) = killedAfterReady(GUEST_ROWS)
    restarted.remote.listedOnly += listedFile("lower", dataset = "0000aaaa-0000")
    assertBuildKept(restarted, killed, targetChanged = true)
  }

  @Test
  fun `a ready build is not adopted when Drive now holds nothing`() = runTest {
    val (restarted, killed) = killedAfterReady(GUEST_ROWS)
    restarted.remote.stored.clear()
    assertBuildKept(restarted, killed, targetChanged = true)
  }

  @Test
  fun `a ready build is not adopted when Drive cannot be listed`() = runTest {
    val (restarted, killed) = killedAfterReady(GUEST_ROWS)
    restarted.remote.failAlways("list", GoogleApiError.Network)
    assertBuildKept(restarted, killed, targetChanged = false)
  }

  @Test
  fun `one dataset file holds the data at every point and the guest never changes`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    val files = mutableMapOf<Int, Int>()
    bed.harness.atCheckpoint = {
      if (it is SyncCheckpoint.AssociationStep) {
        files[it.step] = bed.googleFiles().size
        assertEquals(guest, bed.harness.guestRows())
        assertTrue(bed.fixture.factory.fileOf(Dataset.Guest).exists())
      }
    }

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals((11..17).associateWith { if (it == 11) 0 else 1 }, files)
  }

  // A file of the same ID that no record names.

  @Test fun `a stale building file is replaced`() = runTest { assertStaleReplaced(applied = false) }

  @Test
  fun `a stale building file with applied files is replaced`() = runTest {
    assertStaleReplaced(applied = true)
  }

  @Test
  fun `a stale ready file of another owner is never touched and the join fails`() = runTest {
    assertStaleKept(StaleFile(AssociationState.Ready, subject = "someone-else"))
  }

  @Test
  fun `a stale ready file with a verified base is never touched and the join fails`() = runTest {
    assertStaleKept(StaleFile(AssociationState.Ready, verified = true))
  }

  @Test
  fun `a stale ready file with a staged file is never touched and the join fails`() = runTest {
    assertStaleKept(StaleFile(AssociationState.Ready, staged = true))
  }

  @Test
  fun `a stale file with a verified base is never touched and the join fails`() = runTest {
    assertStaleKept(StaleFile(AssociationState.Building, verified = true))
  }

  @Test
  fun `a stale file with a staged file is never touched and the join fails`() = runTest {
    assertStaleKept(StaleFile(AssociationState.Building, staged = true))
  }

  @Test
  fun `a stale file without sync state is never touched and the join fails`() = runTest {
    assertStaleKept(StaleFile(association = null))
  }

  @Test
  fun `a stale file that cannot be read is never touched and the join fails`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    val file =
        bed.fixture.factory.fileOf(DRIVE_DATASET).apply { writeText("this is not a database") }

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals("this is not a database", file.readText())
    assertNothingChanged(bed, guest)
    assertEquals(listOf<Class<*>>(JoinFailure.EarlierAttemptKept::class.java), bed.joinFailures())
  }

  // The Drive side.

  @Test
  fun `a listing that fails leaves everything as it was`() = runTest {
    assertJoinFails { it.remote.failAlways("list", GoogleApiError.Network) }
  }

  @Test
  fun `a listing without Google's time leaves everything as it was`() = runTest {
    assertJoinFails { it.remote.serverTime = null }
  }

  @Test
  fun `a missing Drive token leaves everything as it was`() = runTest {
    assertJoinFails {
      it.harness.client.queue.add(GoogleAccessResult.Failure(GoogleAccessError.Network))
    }
  }

  @Test
  fun `a download that fails leaves everything as it was`() = runTest {
    assertJoinFails { it.remote.failAlways("download", GoogleApiError.Network) }
  }

  @Test
  fun `files that need a newer app leave everything as it was and ask to inspect again`() =
      runTest {
        assertJoinTargetChanged {
          it.remote.listedOnly +=
              listedFile("newer", dataset = DRIVE_DATASET.id.value, formatVersion = 99)
        }
      }

  @Test
  fun `a lower dataset listed since the inspection leaves everything as it was and asks again`() =
      runTest {
        assertJoinTargetChanged {
          it.remote.listedOnly += listedFile("lower", dataset = "0000aaaa-0000")
        }
      }

  @Test
  fun `a join asked for a dataset that is no longer the target never fails the same way twice`() =
      runTest {
        val bed = bed().apply { drive.standardDataset() }
        val guest = bed.guest(GUEST_ROWS)
        bed.remote.listedOnly += listedFile("lower", dataset = "0000aaaa-0000")
        val changes = targetChanges(bed)

        repeat(2) {
          assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
          assertIs<TransitionState.Idle>(bed.transitions.state.value)
        }

        assertEquals(2, changes.size, "Every run takes its own listing")
        assertNothingChanged(bed, guest)
        assertEquals(emptyList(), bed.failures.failures)
      }

  @Test
  fun `files that keep vanishing leave everything as it was`() = runTest {
    assertJoinFails {
      it.remote.staleListed += listedFile("ghost", dataset = DRIVE_DATASET.id.value)
    }
  }

  @Test
  fun `a failure is reported once with no content and the breadcrumb comes first`() = runTest {
    val bed = bed().apply { drive.standardDataset() }
    bed.guest(GUEST_ROWS)
    bed.remote.failAlways("list", GoogleApiError.Network)

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    val (operation, error) = bed.failures.failures.single()
    assertEquals(DataOperation.DATASET_JOIN, operation)
    assertIs<PrivateApplyFailure.ListingFailed>(error)
    val text = error.stackTraceToString().substringBefore("\tat ")
    assertFalse("secret" in text || DRIVE_DATASET.id.value in text, text)
    assertEquals(SyncBreadcrumb.Join, bed.harness.telemetry.crumbs.first())
  }

  // Helpers.

  private suspend fun TestScope.assertFailsBeforeRetain(step: Int) {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    bed.harness.atCheckpoint = {
      if (it == SyncCheckpoint.AssociationStep(step)) error("killed after step $step")
    }

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertNothingChanged(bed, guest)
    assertEquals(
        TransitionKind.AssociationJoin,
        assertIs<TransitionState.Failed>(bed.transitions.state.value).kind,
    )
    bed.fixture.controller.close()
    val restarted = bed.restart().also(beds::add)
    restarted.start()
    assertEquals(Dataset.Guest, restarted.fixture.openDataset())
    assertEquals(emptyList(), restarted.googleFiles())
    assertNull(restarted.record)
    assertEquals(guest, restarted.harness.guestRows())
  }

  private suspend fun TestScope.assertFailsAfterRetain(step: Int) {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    bed.harness.atCheckpoint = {
      if (it == SyncCheckpoint.AssociationStep(step)) error("killed after step $step")
    }

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    val record = RetainedDatasetRecord(DRIVE_DATASET, guestPendingErase = true)
    assertEquals(record, bed.record)
    assertEquals(1, bed.googleFiles().size)
    assertEquals(guest, bed.harness.guestRows())
    bed.fixture.controller.close()
    val restarted = bed.restart().also(beds::add)
    restarted.start()

    assertEquals(DRIVE_DATASET, restarted.fixture.openDataset())
    assertEquals(record, restarted.record)
    assertEquals(AssociationState.Ready, restarted.syncState(DRIVE_DATASET)?.association)
    val published = restarted.publishPending()
    assertTrue(published.any { it.key.id == "mov-1" }, "The guest rows publish after the restart")
    assertTrue(restarted.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(guest, restarted.harness.guestRows())
  }

  /** A hard kill between steps 15 and 16, restarted: a ready file no record names. */
  private suspend fun TestScope.killedAfterReady(
      guestRows: List<SyncAggregate>,
      files: File = directory,
  ): Pair<JoinTestBed, JoinTestBed.Killed> {
    val bed = bed(files).apply { drive.standardDataset() }
    bed.guest(guestRows)
    bed.killAt(15)
    assertNull(bed.association.join(DRIVE_DATASET.id).await())
    val killed = checkNotNull(bed.killed)
    bed.fixture.controller.close()
    return bed.restart(killed.files, killed.record).also(beds::add) to killed
  }

  private suspend fun TestScope.assertBuildKept(
      restarted: JoinTestBed,
      killed: JoinTestBed.Killed,
      targetChanged: Boolean,
  ) {
    val before = restarted.rowsOf(DRIVE_DATASET, killed.files)
    val stateBefore =
        restarted.withDatabase(DRIVE_DATASET, killed.files) {
          SyncStateStore(it, Dispatchers.Unconfined).current()
        }

    val changes = targetChanges(restarted)

    val result = restarted.association.join(DRIVE_DATASET.id).await()

    assertEquals(targetChanged, result != null)
    assertEquals(if (targetChanged) 1 else 0, changes.size)
    assertEquals(before, restarted.rowsOf(DRIVE_DATASET, killed.files))
    assertEquals(
        stateBefore,
        restarted.withDatabase(DRIVE_DATASET, killed.files) {
          SyncStateStore(it, Dispatchers.Unconfined).current()
        },
    )
    assertTrue(restarted.fixture.factory.deleted.isEmpty())
    assertNull(restarted.record)
  }

  private fun assertNothingChanged(bed: JoinTestBed, guest: List<SyncAggregate>) {
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(guest, bed.harness.guestRows())
    assertNull(bed.record)
  }

  /** The Drive listing no longer names the requested dataset: nothing changes, nothing fails. */
  private suspend fun TestScope.assertJoinTargetChanged(prepare: (JoinTestBed) -> Unit) {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    prepare(bed)
    val changes = targetChanges(bed)

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(1, changes.size)
    assertNothingChanged(bed, guest)
    assertEquals(emptyList(), bed.googleFiles())
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
    assertEquals(0, bed.remote.count("download"))
  }

  private fun TestScope.targetChanges(bed: JoinTestBed): List<Unit> {
    val changes = mutableListOf<Unit>()
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
      bed.association.targetChanged.collect { changes += it }
    }
    return changes
  }

  private suspend fun TestScope.assertJoinFails(prepare: (JoinTestBed) -> Unit) {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    prepare(bed)

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertNothingChanged(bed, guest)
    assertEquals(emptyList(), bed.googleFiles())
    assertIs<TransitionState.Failed>(bed.transitions.state.value)
    assertEquals(
        listOf(DataOperation.DATASET_JOIN),
        bed.failures.failures.map { it.first }.filter { it == DataOperation.DATASET_JOIN },
    )
  }

  private class StaleFile(
      val association: AssociationState?,
      val verified: Boolean = false,
      val staged: Boolean = false,
      val applied: Boolean = false,
      val subject: String = DRIVE_DATASET.subject,
  )

  private fun writeStale(bed: JoinTestBed, stale: StaleFile) {
    bed.withDatabase(DRIVE_DATASET) { database ->
      if (stale.association != null) {
        val store = SyncStateStore(database, Dispatchers.Unconfined)
        database.transaction {
          with(store) { this@transaction.create(stale.subject, stale.association) }
        }
      }
      database.syncQueries.deleteAllOutbox()
      if (stale.verified) database.syncQueries.updateVerifiedBase("base-1")
      if (stale.applied) database.syncQueries.insertAppliedFile("file-1", "base")
      if (stale.staged) database.syncQueries.updateStagedFile("file-2", "base", "sha", "md5", 1)
      database.upsertAggregateRaw(movimientoAggregate(MARKER, ownStamp(1)))
    }
  }

  private suspend fun TestScope.assertStaleReplaced(applied: Boolean) {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    writeStale(bed, StaleFile(AssociationState.Building, applied = applied))

    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(listOf<Dataset>(DRIVE_DATASET), bed.fixture.factory.deleted)
    assertFalse(bed.rowsOf(DRIVE_DATASET).any { it.key.id == MARKER })
    assertTrue(bed.rowsOf(DRIVE_DATASET).any { it.key.id == "mov-drive" })
    assertEquals(DRIVE_DATASET, bed.fixture.openDataset())
    assertEquals(guest, bed.harness.guestRows())
  }

  private suspend fun TestScope.assertStaleKept(stale: StaleFile) {
    val bed = bed().apply { drive.standardDataset() }
    val guest = bed.guest(GUEST_ROWS)
    writeStale(bed, stale)
    val before = bed.rowsOf(DRIVE_DATASET)
    val stateBefore = bed.syncState(DRIVE_DATASET)

    assertNull(bed.association.join(DRIVE_DATASET.id).await())

    assertEquals(before, bed.rowsOf(DRIVE_DATASET))
    assertEquals(stateBefore, bed.syncState(DRIVE_DATASET))
    assertTrue(bed.fixture.factory.deleted.isEmpty())
    assertNothingChanged(bed, guest)
    assertEquals(listOf<Class<*>>(JoinFailure.EarlierAttemptKept::class.java), bed.joinFailures())
  }

  private fun JoinTestBed.joinFailures(): List<Class<*>> =
      failures.failures
          .filter { it.first == DataOperation.DATASET_JOIN }
          .map { it.second::class.java }

  private fun TestScope.bed(files: File = directory): JoinTestBed {
    files.mkdirs()
    return JoinTestBed(this, files).also(beds::add)
  }
}
