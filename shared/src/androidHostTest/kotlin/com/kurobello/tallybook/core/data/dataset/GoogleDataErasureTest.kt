package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncAggregate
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.IOException

private val GUEST_ROW = movimientoAggregate("mov-guest", ownStamp(1))
private val GOOGLE_ROW = movimientoAggregate("mov-google", ownStamp(2))

private object ErasureNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

/**
 * Stores everything as the fake does except [clear], which fails the way a dead DataStore would.
 */
private class FailingClear(private val delegate: FakeRetainedDatasetRepository) :
    RetainedDatasetRepository by delegate {
  var failing = true

  override suspend fun clear(subject: String, authority: ClearAuthority): DataOutcome<Unit> =
      if (failing) DataOutcome.Failure(DataError.Local(IOException("DataStore")))
      else delegate.clear(subject, authority)
}

/** One app process over [files]: a real controller and transitions with the erasure on top. */
@OptIn(ExperimentalCoroutinesApi::class)
private class Phone(test: TestScope, files: File, record: RetainedRecord?) {
  val fixture = TransitionsFixture(test, files, requireGoogleFile = true)
  val retained = FailingClear(fixture.retained).apply { failing = false }
  val transitions = fixture.transitions(test.backgroundScope)
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  private val storage =
      AssociationStorage(fixture.controller, fixture.factory, ErasureNode, dispatcher)
  val bed = LocalDataBed(files)
  val artifacts = FakeLocalArtifacts()
  private val eraser =
      RetainedDatasetEraser(
          fixture.controller,
          retained,
          storage,
          artifacts,
          bed.protectedCopies,
          ErasureGate(),
      )
  val guestEraser = GuestEraser(retained, fixture.controller, storage, DataFailureReporter.None)
  val erasure = GoogleDataErasure(transitions, fixture.controller, eraser, retained, guestEraser)

  init {
    fixture.retained.set(record)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
  }

  val record: RetainedRecord?
    get() = fixture.retained.only

  val selection: StartupSelection?
    get() = (transitions.state.value as? TransitionState.Idle)?.selection
}

@OptIn(ExperimentalCoroutinesApi::class)
class GoogleDataErasureTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("erasure").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `erasing deletes only the Google files and the record and leaves the guest intact`() =
      runTest {
        seed(Dataset.Guest, GUEST_ROW)
        val guestBefore = rowsOf(Dataset.Guest)
        seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
        val sidecars = sidecarsOf(TEST_GOOGLE_DATASET)
        val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None))
        assertEquals(TEST_GOOGLE_DATASET, phone.fixture.openDataset())

        val result = phone.erasure.erase()
        runCurrent()

        assertNotNull(result.await())
        assertFalse(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
        sidecars.forEach { assertFalse(it.exists(), it.name) }
        assertEquals(listOf<Dataset>(TEST_GOOGLE_DATASET), phone.fixture.factory.deleted)
        assertTrue(phone.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(guestBefore, rowsOf(Dataset.Guest))
        assertNull(phone.record)
        assertEquals(
            TEST_GOOGLE_LINK,
            (phone.fixture.links.state.value as DataOutcome.Success).data,
        )
      }

  @Test
  fun `the link stays so selection opens the guest with the association offer`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None))

    phone.erasure.erase()
    runCurrent()

    assertEquals(Dataset.Guest, phone.fixture.openDataset())
    assertEquals(StartupSelection.OpenGuest(offerAssociation = true), phone.selection)
  }

  @Test
  fun `the shell leaving later completes the close the erase waits for`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None))
    val session =
        checkNotNull((phone.fixture.controller.active.value as ActiveDataset.Open).session)
    assertTrue(phone.fixture.controller.attachShell(session.key))

    val result = phone.erasure.erase()
    runCurrent()

    assertIs<TransitionState.Working>(phone.transitions.state.value)
    assertTrue(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertNotNull(phone.record)

    phone.fixture.controller.releaseShell(session.key)
    runCurrent()

    assertNotNull(result.await())
    assertFalse(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertNull(phone.record)
  }

  @Test
  fun `a failed delete keeps the record and the guest, and its retry finishes the erase`() =
      runTest {
        seed(Dataset.Guest, GUEST_ROW)
        val guestBefore = rowsOf(Dataset.Guest)
        seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
        val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None))
        phone.fixture.factory.failDeletes = true

        assertNull(phone.erasure.erase().also { runCurrent() }.await())

        val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
        assertEquals(TransitionKind.EraseGoogleData, failed.kind)
        assertEquals(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None), phone.record)
        assertEquals(guestBefore, rowsOf(Dataset.Guest))

        phone.fixture.factory.failDeletes = false
        failed.retry()
        runCurrent()

        assertFalse(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
        assertNull(phone.record)
        assertEquals(Dataset.Guest, phone.fixture.openDataset())
        assertEquals(guestBefore, rowsOf(Dataset.Guest))
      }

  @Test
  fun `a failure between deleting the file and clearing the record is an error at startup`() =
      runTest {
        seed(Dataset.Guest, GUEST_ROW)
        val guestBefore = rowsOf(Dataset.Guest)
        seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
        val record = RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None)
        val phone = start(record)
        phone.retained.failing = true

        assertNull(phone.erasure.erase().also { runCurrent() }.await())

        assertFalse(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
        assertEquals(record, phone.record)

        val restarted = start(phone.record)

        assertEquals(Dataset.Guest, restarted.fixture.openDataset())
        val selection = assertIs<StartupSelection.GuestWithError>(restarted.selection)
        assertIs<DataError.RetainedDatasetFileMissing>(selection.reason)
        assertFalse(restarted.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
        assertEquals(record, restarted.record)
        assertEquals(guestBefore, rowsOf(Dataset.Guest))
      }

  @Test
  fun `retrying the missing file error clears the record and offers the association`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    val guestBefore = rowsOf(Dataset.Guest)
    val record = RetainedRecord(TEST_GOOGLE_DATASET, guestClaim = GuestClaim.None)
    val phone = start(record)
    assertIs<DataError.RetainedDatasetFileMissing>(
        assertIs<StartupSelection.GuestWithError>(phone.selection).reason
    )

    phone.transitions.retrySelection()
    runCurrent()

    assertNull(phone.record)
    assertEquals(StartupSelection.OpenGuest(offerAssociation = true), phone.selection)
    assertEquals(Dataset.Guest, phone.fixture.openDataset())
    assertEquals(guestBefore, rowsOf(Dataset.Guest))
  }

  @Test
  fun `erasing with no record deletes nothing and leaves the guest open`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    val guestBefore = rowsOf(Dataset.Guest)
    val phone = start(record = null)

    assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

    assertTrue(phone.fixture.factory.deleted.isEmpty())
    assertEquals(Dataset.Guest, phone.fixture.openDataset())
    assertEquals(guestBefore, rowsOf(Dataset.Guest))
  }

  @Test
  fun `erasing clears the exports and the account's copies and leaves another account untouched`() =
      runTest {
        seed(Dataset.Guest, GUEST_ROW)
        seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
        val other = Dataset.Google(DatasetId.parse("bbbb0001-bbbb")!!, "subject-b")
        val otherRecord = RetainedRecord(other, GuestClaim.None)
        seed(other, GOOGLE_ROW)
        val record = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None)
        val phone = start(record)
        phone.fixture.retained.set(RetainedState(listOf(record, otherRecord)))
        phone.bed.saveCopy(TEST_GOOGLE_DATASET)
        phone.bed.saveCopy(other)
        val before = phone.bed.snapshot(other.subject, listOf(other))

        assertNotNull(phone.erasure.erase().also { runCurrent() }.await())

        assertTrue(phone.bed.copiesOf(TEST_GOOGLE_DATASET.subject).isEmpty())
        assertEquals(
            listOf<ExportOwner>(ExportOwner.Account(TEST_GOOGLE_DATASET.subject)),
            phone.artifacts.clearedOwners,
        )
        assertEquals(before, phone.bed.snapshot(other.subject, listOf(other)))
        assertEquals(listOf(otherRecord), phone.fixture.retained.current.records)
        assertEquals(Dataset.Guest, phone.fixture.openDataset())
      }

  @Test
  fun `a retry after a failed delete erases the account that was open, not the guest that reopened`() =
      runTest {
        seed(Dataset.Guest, GUEST_ROW)
        seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
        val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None))
        phone.bed.saveCopy(TEST_GOOGLE_DATASET)
        phone.fixture.factory.failDeletes = true

        assertNull(phone.erasure.erase().also { runCurrent() }.await())
        val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
        assertEquals(Dataset.Guest, phone.fixture.openDataset())

        phone.fixture.factory.failDeletes = false
        failed.retry()
        runCurrent()

        assertNull(phone.record)
        assertTrue(phone.bed.copiesOf(TEST_GOOGLE_DATASET.subject).isEmpty())
      }

  // ---- the flagged guest copy --------------------------------------------------------------

  @Test
  fun `a moved guest copy that the dataset holds goes with the account's data`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GUEST_ROW)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.Moved))

    val result = phone.erasure.erase().also { runCurrent() }.await()

    assertEquals(LocalEraseResult.Erased, result)
    assertTrue(Dataset.Guest in phone.fixture.factory.deleted)
    assertFalse(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertNull(phone.record)
    assertEquals(Dataset.Guest, phone.fixture.openDataset())
    assertTrue(rowsOf(Dataset.Guest).none { it.key == GUEST_ROW.key })
  }

  @Test
  fun `a diverged claim refuses the erase and changes nothing`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val record = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.Diverged)
    val phone = start(record)

    assertRefusedUnchanged(phone, record, LocalEraseRefusal.GuestCopyDiverged)
  }

  @Test
  fun `a guest that holds more than the dataset refuses the erase even before the claim says so`() =
      runTest {
        seed(Dataset.Guest, GUEST_ROW)
        seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
        val record = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.Moved)
        val phone = start(record)

        assertRefusedUnchanged(phone, record, LocalEraseRefusal.GuestCopyDiverged)
      }

  @Test
  fun `an unreadable guest copy refuses the erase and changes nothing`() = runTest {
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    File(directory, "tallybook-${Dataset.Guest.id}.db").writeText("this is not a database")
    val record = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.Moved)
    val phone = start(record)

    assertRefusedUnchanged(
        phone,
        record,
        LocalEraseRefusal.GuestCopyUnchecked,
        readableGuest = false,
    )
  }

  @Test
  fun `an account without a claim leaves the guest alone`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val guestBefore = rowsOf(Dataset.Guest)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None))

    assertEquals(LocalEraseResult.Erased, phone.erasure.erase().also { runCurrent() }.await())

    assertTrue(Dataset.Guest !in phone.fixture.factory.deleted)
    assertEquals(guestBefore, rowsOf(Dataset.Guest))
  }

  @Test
  fun `a claim of another account is not this account's guest copy`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val other = Dataset.Google(DatasetId.parse("bbbb0001-bbbb")!!, "subject-b")
    seed(other, GUEST_ROW)
    val guestBefore = rowsOf(Dataset.Guest)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None))
    phone.fixture.retained.set(
        RetainedState(
            listOf(
                RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None),
                RetainedRecord(other, GuestClaim.Diverged),
            )
        )
    )

    assertEquals(LocalEraseResult.Erased, phone.erasure.erase().also { runCurrent() }.await())

    assertEquals(guestBefore, rowsOf(Dataset.Guest))
  }

  @Test
  fun `a retry finishes with the guest copy decision the confirmation was given under`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GUEST_ROW)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.Moved))
    phone.fixture.factory.failDeletesOf = Dataset.Guest

    assertNull(phone.erasure.erase().also { runCurrent() }.await())
    val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
    // The dataset is already gone, so the copy can no longer be compared with it.
    assertFalse(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertNotNull(phone.record)

    phone.fixture.factory.failDeletesOf = null
    failed.retry()
    runCurrent()

    assertNull(phone.record)
    assertTrue(Dataset.Guest in phone.fixture.factory.deleted)
    assertEquals(Dataset.Guest, phone.fixture.openDataset())
  }

  @Test
  fun `a marked record is never erased locally`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val phone = start(RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None))
    val record = RetainedRecord(TEST_GOOGLE_DATASET, GuestClaim.None, googleErasePending = true)
    phone.fixture.retained.set(record)

    assertNull(phone.erasure.erase().also { runCurrent() }.await())

    assertTrue(phone.fixture.factory.fileOf(TEST_GOOGLE_DATASET).exists())
    assertEquals(record, phone.record)
  }

  private suspend fun TestScope.assertRefusedUnchanged(
      phone: Phone,
      record: RetainedRecord,
      reason: LocalEraseRefusal,
      readableGuest: Boolean = true,
  ) {
    val guestBefore = if (readableGuest) rowsOf(Dataset.Guest) else emptyList()
    val googleBefore = rowsOf(TEST_GOOGLE_DATASET)

    val result = phone.erasure.erase().also { runCurrent() }.await()

    assertEquals(LocalEraseResult.Refused(reason), result)
    assertTrue(phone.fixture.factory.deleted.isEmpty())
    assertEquals(record, phone.record)
    if (readableGuest) assertEquals(guestBefore, rowsOf(Dataset.Guest))
    assertEquals(googleBefore, rowsOf(TEST_GOOGLE_DATASET))
    assertEquals(TEST_GOOGLE_DATASET, phone.fixture.openDataset())
    assertIs<TransitionState.Idle>(phone.transitions.state.value)
    assertEquals(0, phone.artifacts.clears)
  }

  private fun TestScope.start(record: RetainedRecord?): Phone {
    val phone = Phone(this, directory, record)
    fixtures += phone.fixture
    phone.transitions.start()
    runCurrent()
    return phone
  }

  private fun seed(dataset: Dataset, row: SyncAggregate) =
      withFile(dataset) { it.upsertAggregateRaw(row) }

  private fun sidecarsOf(dataset: Dataset.Google): List<File> =
      listOf("-wal", "-shm", "-journal").map {
        File(directory, "tallybook-${dataset.id}.db$it").apply { writeText("x") }
      }

  private fun rowsOf(dataset: Dataset): List<SyncAggregate> =
      withFile(dataset) { it.selectAllAggregates() }

  private fun <T> withFile(dataset: Dataset, block: (TallybookDatabase) -> T): T {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }
}
