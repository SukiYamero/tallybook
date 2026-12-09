package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.IOException

private val ALL_GUEST_ROWS = GUEST_SEED_ROWS + GUEST_USER_ROWS

private object Node : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private class RecordingFailures : DataFailureReporter {
  val failures = mutableListOf<Pair<DataOperation, Throwable>>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += operation to cause
  }
}

private class CountingRetained(private val delegate: RetainedDatasetRepository) :
    RetainedDatasetRepository by delegate {
  var reads = 0

  override val state = delegate.state.onEach { reads++ }
}

private object NoScope : TransitionScope {
  override fun reportProgress(fraction: Float?) = Unit

  override fun onFailure(cleanup: suspend () -> Unit) = Unit
}

/** The app as it is after a restart: every driver, store and controller built anew over [files]. */
@OptIn(ExperimentalCoroutinesApi::class)
private class Device(test: TestScope, files: File, record: RetainedRecord?) {
  val fixture = TransitionsFixture(test, files, requireGoogleFile = true)
  val failures = RecordingFailures()
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  private val storage =
      AssociationStorage(fixture.controller, fixture.factory, Node, dispatcher, failures)
  val recordReads = CountingRetained(fixture.retained)
  val eraser = GuestEraser(recordReads, fixture.controller, storage, failures)
  val orphanReporter = RecordingOrphanReporter()
  val recovery =
      DatasetRecovery(
          fixture.retained,
          storage,
          eraser,
          NoOrphanLedger,
          orphanReporter,
          fixture.links,
          failures,
      )
  val transitions = fixture.transitions(test.backgroundScope, recovery)
  val trigger = GuestEraseTrigger(transitions, eraser, test.backgroundScope)

  init {
    fixture.retained.set(record)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val guestSource =
        DatabaseGuestUserDataSource(fixture.controller, fixture.factory, dispatcher, failures)
    fixture.guestHasUserData = { guestSource.hasUserData() }
  }

  val record: RetainedRecord?
    get() = fixture.retained.only

  val keptOrphanReports: Int
    get() = orphanReporter.reports.size

  val deletedFiles: List<Dataset>
    get() = fixture.factory.deleted
}

/** What a process kill leaves behind: a copy of the files and the record at that instant. */
private class Killed(
    val files: File,
    val record: RetainedRecord?,
    val guestRows: List<SyncAggregate>,
)

@OptIn(ExperimentalCoroutinesApi::class)
class AssociationRecoveryTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("recovery").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  // Failure injection at each association step, then a restart.

  @Test
  fun `a kill after step 1 restarts on the guest with nothing created`() = runTest {
    val killed = killAfter(step = 1)
    val device = restart(killed)

    assertTrue(googleFiles(killed.files).isEmpty())
    startAndSettle(device)

    assertGuestOnly(device, killed)
    assertTrue(googleFiles(killed.files).isEmpty())
  }

  @Test
  fun `a kill after step 2 deletes the building file and keeps the guest`() = runTest {
    assertBuildingLeftoverIsDeleted(killAfter(step = 2))
  }

  @Test
  fun `a kill after step 3 deletes the building file and keeps the guest`() = runTest {
    assertBuildingLeftoverIsDeleted(killAfter(step = 3))
  }

  @Test
  fun `a kill after step 4 keeps and reports the ready file and a new move leaves one record`() =
      runTest {
        val killed = killAfter(step = 4)
        val orphan = googleFiles(killed.files).single()
        val device = restart(killed)

        startAndSettle(device)

        assertGuestOnly(device, killed)
        assertEquals(listOf(orphan), googleFiles(killed.files))
        assertEquals(1, device.keptOrphanReports)

        val harness = AssociationHarness(device.fixture, device.transitions, this)
        assertNotNull(harness.association.move().await())
        val record = checkNotNull(device.record)
        assertEquals(GuestClaim.Moved, record.guestClaim)
        assertNotEquals(orphan, record.dataset.id.toString())
        assertEquals(record.dataset, device.fixture.openDataset())
      }

  @Test
  fun `a kill after step 5 reopens the one Google dataset and keeps the guest until backed up`() =
      runTest {
        assertRecordedKillKeepsTheGuestThenErasesOnce(killAfter(step = 5))
      }

  @Test
  fun `a kill after step 6 reopens the one Google dataset and keeps the guest until backed up`() =
      runTest {
        assertRecordedKillKeepsTheGuestThenErasesOnce(killAfter(step = 6))
      }

  // Orphan files.

  @Test
  fun `a building file no record names is deleted with its sidecars and the guest stays`() =
      runTest {
        val files = directory
        writeGuest(files)
        writeGoogle(files, ORPHAN, AssociationState.Building)
        val wal = File(files, "tallybook-${ORPHAN.id}.db-wal").apply { writeText("x") }
        val device = device(files, record = null)

        device.recovery.recover(NoScope)

        assertFalse(device.fixture.factory.fileOf(ORPHAN).exists())
        assertFalse(wal.exists())
        assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(listOf(ORPHAN.id), device.deletedFiles.map { it.id })
        assertEquals(0, device.keptOrphanReports)
      }

  @Test
  fun `a ready file no record names is kept and reported`() = runTest {
    assertKept(AssociationState.Ready)
  }

  @Test
  fun `a building file with a verified base is kept and reported`() = runTest {
    assertKept(AssociationState.Building, Published.VerifiedBase)
  }

  @Test
  fun `a building file with a staged file is kept and reported`() = runTest {
    assertKept(AssociationState.Building, Published.StagedFile)
  }

  @Test
  fun `a building file with applied files and nothing else is deleted and not reported`() =
      runTest {
        writeGuest(directory)
        writeGoogle(directory, ORPHAN, AssociationState.Building, published = Published.AppliedFile)
        val device = device(directory, record = null)

        device.recovery.recover(NoScope)

        assertFalse(device.fixture.factory.fileOf(ORPHAN).exists())
        assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(listOf(ORPHAN.id), device.deletedFiles.map { it.id })
        assertEquals(0, device.keptOrphanReports)
      }

  @Test
  fun `a ready file with an applied file is kept and reported`() = runTest {
    assertKept(AssociationState.Ready, Published.AppliedFile)
  }

  @Test
  fun `a building file with a verified base and an applied file is kept and reported`() = runTest {
    assertKept(AssociationState.Building, Published.AppliedFile, verified = true)
  }

  @Test
  fun `a file with applied files that the record names is never touched`() = runTest {
    writeGuest(directory)
    writeGoogle(directory, ORPHAN, AssociationState.Building, published = Published.AppliedFile)
    val device = device(directory, record = RetainedRecord(ORPHAN, guestClaim = GuestClaim.None))

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(ORPHAN).exists())
    assertTrue(device.deletedFiles.isEmpty())
  }

  @Test
  fun `a building file is kept and reported while the guest database is missing`() = runTest {
    writeGoogle(directory, ORPHAN, AssociationState.Building)
    val device = device(directory, record = null)

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(ORPHAN).exists())
    assertEquals(1, device.keptOrphanReports)
    assertTrue(device.deletedFiles.isEmpty())
  }

  @Test
  fun `a file that cannot be read is kept and reported`() = runTest {
    writeGuest(directory)
    File(directory, "tallybook-${ORPHAN.id}.db").writeText("this is not a database")
    val device = device(directory, record = null)

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(ORPHAN).exists())
    assertEquals(1, device.keptOrphanReports)
    assertTrue(device.deletedFiles.isEmpty())
  }

  @Test
  fun `a file without sync state is kept and reported`() = runTest {
    writeGuest(directory)
    withFile(directory, ORPHAN) {}
    val device = device(directory, record = null)

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(ORPHAN).exists())
    assertEquals(1, device.keptOrphanReports)
  }

  @Test
  fun `a building file the record names is never deleted and another one is`() = runTest {
    val recorded = TEST_GOOGLE_DATASET
    writeGuest(directory)
    writeGoogle(directory, recorded, AssociationState.Building)
    writeGoogle(directory, ORPHAN, AssociationState.Building)
    writeGoogle(directory, OTHER, AssociationState.Ready, verified = true)
    val device = device(directory, RetainedRecord(recorded, GuestClaim.None))

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(recorded).exists())
    assertFalse(device.fixture.factory.fileOf(ORPHAN).exists())
    assertTrue(device.fixture.factory.fileOf(OTHER).exists())
    assertEquals(RetainedRecord(recorded, GuestClaim.None), device.record)
  }

  @Test
  fun `a building file the record names with a pending erase is never deleted`() = runTest {
    writeGuest(directory)
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Building)
    val device = device(directory, pendingRecord())

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertTrue(device.deletedFiles.isEmpty())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)
  }

  @Test
  fun `an unreadable record deletes nothing`() = runTest {
    writeGuest(directory)
    writeGoogle(directory, ORPHAN, AssociationState.Building)
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
    val device = device(directory, record = null)
    device.fixture.retained.failReads(DataError.Local(IOException("read")))

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(ORPHAN).exists())
    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertTrue(device.deletedFiles.isEmpty())
  }

  // The guest erase decision.

  @Test
  fun `a pending erase at startup deletes the guest and clears the flag once the dataset backs it up`() =
      runTest {
        writeGuest(directory)
        writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
        val device = device(directory, pendingRecord())

        startAndSettle(device)

        assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(listOf<Dataset>(Dataset.Guest), device.deletedFiles)
        assertEquals(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None), device.record)
        assertEquals(TEST_GOOGLE_DATASET, device.fixture.openDataset())
      }

  @Test
  fun `the guest is kept unless the Google dataset is ready owned verified and fully uploaded`() =
      runTest {
        val cases =
            listOf(
                Case("no verified base", AssociationState.Ready, verified = false),
                Case("still building", AssociationState.Building, verified = true),
                Case("rows waiting in the outbox", AssociationState.Ready, true, pending = true),
                Case("another owner", AssociationState.Ready, true, subject = "someone-else"),
            )
        cases.forEach { case ->
          val files = Files.createTempDirectory(directory.toPath(), "case").toFile()
          writeGuest(files)
          writeGoogle(
              files,
              TEST_GOOGLE_DATASET,
              case.association,
              case.verified,
              case.pending,
              case.subject,
          )
          val device = device(files, pendingRecord())

          device.recovery.recover(NoScope)

          assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists(), case.name)
          assertTrue(device.deletedFiles.isEmpty(), case.name)
          assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim, case.name)
        }
      }

  @Test
  fun `an unreadable Google file never erases the guest`() = runTest {
    writeGuest(directory)
    File(directory, "tallybook-${TEST_GOOGLE_DATASET.id}.db").writeText("this is not a database")
    val device = device(directory, pendingRecord())

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)
    assertEquals(
        1,
        device.failures.failures.count { it.first == DataOperation.DATASET_ERASE_GUEST },
    )
  }

  @Test
  fun `with two records only the one that holds the claim is evaluated`() = runTest {
    val claimed = Dataset.Google(DatasetId.parse("dataset-claimed")!!, "subject-claimed")
    writeGuest(directory)
    // The unclaimed account backs up everything and must not be what erases the guest.
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
    writeGoogle(directory, claimed, AssociationState.Ready, verified = false)
    val device = device(directory, null)
    val unclaimed = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None)
    val holder = RetainedRecord(claimed, GuestClaim.Moved)
    device.fixture.retained.set(RetainedState(listOf(unclaimed, holder), claimed.subject))

    device.eraser.eraseIfBackedUp()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(listOf(unclaimed, holder), device.fixture.retained.current.records)
  }

  @Test
  fun `the account that backs up the guest erases it and releases only its own claim`() = runTest {
    val claimed = Dataset.Google(DatasetId.parse("dataset-claimed")!!, "subject-claimed")
    writeGuest(directory)
    // The other account's dataset is not backed up, and says nothing about the guest.
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = false)
    writeGoogle(directory, claimed, AssociationState.Ready, verified = true)
    val device = device(directory, null)
    val unclaimed = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None)
    device.fixture.retained.set(
        RetainedState(
            listOf(unclaimed, RetainedRecord(claimed, GuestClaim.Moved)),
            TEST_GOOGLE_DATASET.subject,
        )
    )

    device.eraser.eraseIfBackedUp()

    assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(
        listOf(unclaimed, RetainedRecord(claimed, GuestClaim.None)),
        device.fixture.retained.current.records,
    )
    assertTrue(device.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertTrue(device.fixture.factory.fileOf(claimed).exists())
  }

  @Test
  fun `a diverged claim never erases the guest`() = runTest {
    writeGuest(directory)
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
    val device = device(directory, RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.Diverged))

    device.eraser.eraseIfBackedUp()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.Diverged, checkNotNull(device.record).guestClaim)
    assertFalse(device.eraser.hasPendingErase())
  }

  @Test
  fun `an open guest is never erased`() = runTest {
    writeGuest(directory)
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
    val device = device(directory, pendingRecord())
    device.fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)

    device.eraser.eraseIfBackedUp()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)
  }

  @Test
  fun `a failing delete keeps the flag so the next check retries`() = runTest {
    writeGuest(directory)
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
    val device = device(directory, pendingRecord())
    device.fixture.factory.failDeletes = true

    device.eraser.eraseIfBackedUp()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)

    device.fixture.factory.failDeletes = false
    device.eraser.eraseIfBackedUp()

    assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.None, checkNotNull(device.record).guestClaim)
  }

  @Test
  fun `a guest that gained data after the move is kept and the merge is offered`() = runTest {
    val killed = killAfter(step = 6)
    val google = checkNotNull(killed.record).dataset
    withFile(killed.files, Dataset.Guest) {
      it.upsertAggregateRaw(movimientoAggregate("mov-new", ownStamp(9)))
    }
    val device = restart(killed)
    startAndSettle(device)
    markUploaded(device)

    device.trigger.cycleCompleted()
    runCurrent()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertTrue(device.deletedFiles.isEmpty())
    assertEquals(RetainedRecord(google, GuestClaim.Diverged), device.record)
    assertEquals(
        TransitionState.Idle(
            StartupSelection.OpenGoogle(google, DatasetAccess.Linked, offerMergeGuest = true)
        ),
        device.transitions.state.value,
    )
  }

  @Test
  fun `a diverged claimant merges the guest and the next verified base erases it once`() = runTest {
    val killed = killAfter(step = 6)
    val google = checkNotNull(killed.record).dataset
    withFile(killed.files, Dataset.Guest) {
      it.upsertAggregateRaw(movimientoAggregate("mov-new", ownStamp(9)))
    }
    val device = restart(killed)
    startAndSettle(device)
    markUploaded(device)
    device.trigger.cycleCompleted()
    runCurrent()
    assertEquals(GuestClaim.Diverged, checkNotNull(device.record).guestClaim)

    val harness = AssociationHarness(device.fixture, device.transitions, this)
    assertNotNull(harness.association.mergeGuestInto(google).await())
    runCurrent()

    assertEquals(RetainedRecord(google, GuestClaim.Moved), device.record)
    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertTrue(AggregateKey("movimiento", "mov-new") in rowsOf(killed.files, google).map { it.key })

    markUploaded(device)
    device.trigger.cycleCompleted()
    runCurrent()

    assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(RetainedRecord(google, GuestClaim.None), device.record)
    assertEquals(listOf(Dataset.Guest), device.deletedFiles)
  }

  @Test
  fun `a diverged claim stays with its account so another account is neither offered nor given it`() =
      runTest {
        val claimed = Dataset.Google(DatasetId.parse("dataset-claimed")!!, "subject-claimed")
        writeGuest(directory)
        withFile(directory, Dataset.Guest) {
          it.upsertAggregateRaw(movimientoAggregate("mov-new", ownStamp(9)))
        }
        writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
        writeGoogle(directory, claimed, AssociationState.Ready, verified = true)
        val device = device(directory, null)
        val linked = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None)
        device.fixture.retained.set(
            RetainedState(
                listOf(linked, RetainedRecord(claimed, GuestClaim.Moved)),
                TEST_GOOGLE_DATASET.subject,
            )
        )

        device.eraser.eraseIfBackedUp()

        val diverged = RetainedRecord(claimed, GuestClaim.Diverged)
        assertEquals(listOf(linked, diverged), device.fixture.retained.current.records)
        assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
        assertFalse(device.eraser.hasPendingErase())
        listOf(
                device.fixture.retained.markGuestPendingErase(linked.dataset.subject),
                device.fixture.retained.markGuestDiverged(linked.dataset.subject),
            )
            .forEach { assertIs<DataOutcome.Failure>(it) }
        assertEquals(listOf(linked, diverged), device.fixture.retained.current.records)

        startAndSettle(device)

        assertEquals(
            TransitionState.Idle(
                StartupSelection.OpenGoogle(
                    TEST_GOOGLE_DATASET,
                    DatasetAccess.Linked,
                    offerMergeGuest = false,
                    guestClaimedByAnother = true,
                )
            ),
            device.transitions.state.value,
        )
      }

  @Test
  fun `a guest row edited after the move keeps the guest`() = runTest {
    val killed = killAfter(step = 6)
    withFile(killed.files, Dataset.Guest) {
      it.upsertAggregateRaw(movimientoAggregate("mov-1", ownStamp(50), descripcion = "edited"))
    }
    val device = restart(killed)
    startAndSettle(device)
    markUploaded(device)

    device.trigger.cycleCompleted()
    runCurrent()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.Diverged, checkNotNull(device.record).guestClaim)
  }

  @Test
  fun `a Google row edited after the move does not keep the guest`() = runTest {
    val killed = killAfter(step = 6)
    val google = checkNotNull(killed.record).dataset
    withFile(killed.files, google) {
      it.upsertAggregateRaw(movimientoAggregate("mov-1", ownStamp(50), descripcion = "edited"))
    }
    val device = restart(killed)
    startAndSettle(device)
    markUploaded(device)

    device.trigger.cycleCompleted()
    runCurrent()

    assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(RetainedRecord(google, GuestClaim.None), device.record)
  }

  @Test
  fun `a guest that cannot be read keeps the guest and the flag`() = runTest {
    writeGoogle(directory, TEST_GOOGLE_DATASET, AssociationState.Ready, verified = true)
    val device = device(directory, pendingRecord())
    device.fixture.factory.fileOf(Dataset.Guest).writeText("this is not a database")

    device.eraser.eraseIfBackedUp()

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertTrue(device.deletedFiles.isEmpty())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)
    assertEquals(
        1,
        device.failures.failures.count { it.first == DataOperation.DATASET_ERASE_GUEST },
    )
  }

  // A record whose file is gone.

  @Test
  fun `a record whose file is missing opens the guest with an error and creates nothing`() =
      runTest {
        writeGuest(directory)
        val device = device(directory, RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None))

        startAndSettle(device)

        assertEquals(Dataset.Guest, device.fixture.openDataset())
        val idle = assertIs<TransitionState.Idle>(device.transitions.state.value)
        val selection = assertIs<StartupSelection.GuestWithError>(idle.selection)
        assertIs<DataError.RetainedDatasetFileMissing>(selection.reason)
        assertTrue(googleFiles(directory).isEmpty())
      }

  @Test
  fun `a pending erase with a missing Google file keeps the guest`() = runTest {
    writeGuest(directory)
    val device = device(directory, pendingRecord())

    startAndSettle(device)

    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertTrue(device.deletedFiles.isEmpty())
    assertTrue(googleFiles(directory).isEmpty())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)
  }

  @Test
  fun `a move never resumes into a retained dataset whose file is missing`() = runTest {
    writeGuest(directory)
    val device = device(directory, pendingRecord())
    val harness = AssociationHarness(device.fixture, device.transitions, this)

    assertNull(harness.association.move().await())

    assertTrue(googleFiles(directory).isEmpty())
  }

  // The check after a verified upload.

  @Test
  fun `a verified upload with the flag set erases the guest exactly once`() = runTest {
    val killed = killAfter(step = 6)
    val device = restart(killed)
    startAndSettle(device)
    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())

    device.trigger.cycleCompleted()
    runCurrent()
    assertTrue(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(GuestClaim.Moved, checkNotNull(device.record).guestClaim)

    markUploaded(device)
    repeat(3) {
      device.trigger.cycleCompleted()
      runCurrent()
    }

    assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(listOf<Dataset>(Dataset.Guest), device.deletedFiles)
    val google = checkNotNull(killed.record).dataset
    assertEquals(RetainedRecord(google, GuestClaim.None), device.record)
    assertEquals(google, device.fixture.openDataset())
  }

  @Test
  fun `cycles that complete while a transition blocks the check run it once more at most`() =
      runTest {
        writeGuest(directory)
        directory.resolve("tallybook-${TEST_GOOGLE_DATASET.id}.db").writeText("not a database")
        val device = device(directory, pendingRecord())
        val gate = CompletableDeferred<Unit>()
        launch { device.transitions.exclusively { gate.await() } }
        runCurrent()

        device.trigger.cycleCompleted()
        runCurrent()
        repeat(4) { device.trigger.cycleCompleted() }
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(
            2,
            device.failures.failures.count { it.first == DataOperation.DATASET_ERASE_GUEST },
        )
      }

  @Test
  fun `a cycle with no pending erase never waits for the transition lock`() = runTest {
    writeGuest(directory)
    val device = device(directory, RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None))
    val gate = CompletableDeferred<Unit>()
    launch { device.transitions.exclusively { gate.await() } }
    runCurrent()

    device.trigger.cycleCompleted()
    runCurrent()

    assertEquals(1, device.recordReads.reads)
    gate.complete(Unit)
    runCurrent()
    assertEquals(1, device.recordReads.reads)
  }

  // Helpers.

  private suspend fun TestScope.assertKept(
      association: AssociationState,
      published: Published? = null,
      verified: Boolean = false,
  ) {
    writeGuest(directory)
    writeGoogle(directory, ORPHAN, association, verified = verified, published = published)
    val device = device(directory, record = null)

    device.recovery.recover(NoScope)

    assertTrue(device.fixture.factory.fileOf(ORPHAN).exists())
    assertEquals(1, device.keptOrphanReports)
    assertTrue(device.deletedFiles.isEmpty())
  }

  private suspend fun TestScope.assertBuildingLeftoverIsDeleted(killed: Killed) {
    assertEquals(1, googleFiles(killed.files).size)
    val device = restart(killed)

    startAndSettle(device)

    assertTrue(googleFiles(killed.files).isEmpty())
    assertGuestOnly(device, killed)
    assertEquals(0, device.keptOrphanReports)
  }

  private suspend fun TestScope.assertRecordedKillKeepsTheGuestThenErasesOnce(killed: Killed) {
    val record = checkNotNull(killed.record)
    assertEquals(GuestClaim.Moved, record.guestClaim)
    val device = restart(killed)

    startAndSettle(device)

    assertEquals(record.dataset, device.fixture.openDataset())
    assertEquals(listOf(record.dataset.id.toString()), googleFiles(killed.files))
    assertEquals(killed.guestRows, rowsOf(killed.files, Dataset.Guest))
    assertEquals(
        killed.guestRows.map { it.key }.filterNot { it == SYSTEM_CATEGORIA }.toSet(),
        rowsOf(killed.files, record.dataset).map { it.key }.toSet(),
    )
    assertEquals(record, device.record)
    assertTrue(device.deletedFiles.isEmpty())

    markUploaded(device)
    device.trigger.cycleCompleted()
    runCurrent()

    assertFalse(device.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(RetainedRecord(record.dataset, GuestClaim.None), device.record)
    assertEquals(record.dataset, device.fixture.openDataset())
    assertEquals(listOf(record.dataset.id.toString()), googleFiles(killed.files))
  }

  private fun assertGuestOnly(device: Device, killed: Killed) {
    assertEquals(Dataset.Guest, device.fixture.openDataset())
    assertNull(device.record)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
        device.transitions.state.value,
    )
    assertEquals(killed.guestRows, rowsOf(killed.files, Dataset.Guest))
  }

  private fun TestScope.startAndSettle(device: Device) {
    device.transitions.start()
    runCurrent()
  }

  private fun TestScope.device(files: File, record: RetainedRecord?): Device =
      Device(this, files, record).also { fixtures += it.fixture }

  private fun TestScope.restart(killed: Killed): Device = device(killed.files, killed.record)

  /** Runs the move until [step] is reached, then keeps what is on disk as a kill would. */
  private suspend fun TestScope.killAfter(step: Int): Killed {
    val fixture = TransitionsFixture(this, directory).also(fixtures::add)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val harness = AssociationHarness(fixture, fixture.transitions(backgroundScope), this)
    fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    harness.seedGuest(ALL_GUEST_ROWS)
    val guestRows = harness.guestRows()
    val files = Files.createTempDirectory("killed").toFile()
    var record: RetainedRecord? = null
    harness.atCheckpoint = {
      if (it == AssociationStep(step)) {
        directory.copyRecursively(files, overwrite = true)
        record = fixture.retained.only
        error("killed after step $step")
      }
    }

    assertNull(harness.association.move().await())
    fixture.close()

    return Killed(files, record, guestRows)
  }

  /** What a verified upload leaves in the open Google dataset: a verified base and no outbox. */
  private fun markUploaded(device: Device) {
    val session = (device.fixture.controller.active.value as ActiveDataset.Open).session
    val database = session.scope.get<TallybookDatabase>()
    database.syncQueries.updateVerifiedBase("base-1")
    database.syncQueries.deleteAllOutbox()
  }

  private fun pendingRecord() = RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.Moved)

  private fun googleFiles(files: File): List<String> =
      files
          .listFiles()
          .orEmpty()
          .map { it.name }
          .filter { it.startsWith("tallybook-") && it.endsWith(".db") }
          .map { it.removePrefix("tallybook-").removeSuffix(".db") }
          .filter { it != "guest" }
          .sorted()

  private fun rowsOf(files: File, dataset: Dataset): List<SyncAggregate> =
      withFile(files, dataset) { it.selectAllAggregates() }

  private fun writeGuest(files: File) = withFile(files, Dataset.Guest) {}

  @Suppress("LongParameterList")
  private fun writeGoogle(
      files: File,
      dataset: Dataset.Google,
      association: AssociationState,
      verified: Boolean = false,
      pending: Boolean = false,
      subject: String = dataset.subject,
      published: Published? = null,
  ) {
    withFile(files, dataset) { database ->
      val store = SyncStateStore(database, Dispatchers.Unconfined)
      database.transaction { with(store) { this@transaction.create(subject, association) } }
      database.syncQueries.deleteAllOutbox()
      if (verified || published == Published.VerifiedBase) {
        database.syncQueries.updateVerifiedBase("base-1")
      }
      if (published == Published.AppliedFile)
          database.syncQueries.insertAppliedFile("file-1", "base")
      if (published == Published.StagedFile) {
        database.syncQueries.updateStagedFile("file-2", "base", "sha", "md5", 1)
      }
      if (pending) database.upsertAggregateRaw(movimientoAggregate("mov-pending", ownStamp(1)))
    }
  }

  private fun <T> withFile(files: File, dataset: Dataset, block: (TallybookDatabase) -> T): T {
    val driver = FileDatabaseDriverFactory(files).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }

  private enum class Published {
    VerifiedBase,
    AppliedFile,
    StagedFile,
  }

  private class Case(
      val name: String,
      val association: AssociationState,
      val verified: Boolean,
      val pending: Boolean = false,
      val subject: String = TEST_GOOGLE_DATASET.subject,
  )

  private companion object {
    val ORPHAN = Dataset.Google(DatasetId.parse("0a0a0a0a-0a0a")!!, TEST_GOOGLE_DATASET.subject)
    val OTHER = Dataset.Google(DatasetId.parse("0b0b0b0b-0b0b")!!, TEST_GOOGLE_DATASET.subject)
    val SYSTEM_CATEGORIA = AggregateKey("categoria", "cat-system")
  }
}
