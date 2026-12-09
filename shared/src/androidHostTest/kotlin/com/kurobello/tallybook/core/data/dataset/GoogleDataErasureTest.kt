package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.InstallationIdRepository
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

  override suspend fun clear(): DataOutcome<Unit> =
      if (failing) DataOutcome.Failure(DataError.Local(IOException("DataStore")))
      else delegate.clear()
}

/** One app process over [files]: a real controller and transitions with the erasure on top. */
@OptIn(ExperimentalCoroutinesApi::class)
private class Phone(test: TestScope, files: File, record: RetainedDatasetRecord?) {
  val fixture = TransitionsFixture(test, files, requireGoogleFile = true)
  val retained = FailingClear(fixture.retained).apply { failing = false }
  val transitions = fixture.transitions(test.backgroundScope)
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  private val storage =
      AssociationStorage(fixture.controller, fixture.factory, ErasureNode, dispatcher)
  val erasure = GoogleDataErasure(transitions, fixture.controller, retained, storage)

  init {
    fixture.retained.state.value = DataOutcome.Success(record)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
  }

  val record: RetainedDatasetRecord?
    get() = (fixture.retained.state.value as DataOutcome.Success).data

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
        val phone = start(RetainedDatasetRecord(TEST_GOOGLE_DATASET, guestPendingErase = false))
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
    val phone = start(RetainedDatasetRecord(TEST_GOOGLE_DATASET, guestPendingErase = false))

    phone.erasure.erase()
    runCurrent()

    assertEquals(Dataset.Guest, phone.fixture.openDataset())
    assertEquals(StartupSelection.OpenGuest(offerAssociation = true), phone.selection)
  }

  @Test
  fun `the shell leaving later completes the close the erase waits for`() = runTest {
    seed(Dataset.Guest, GUEST_ROW)
    seed(TEST_GOOGLE_DATASET, GOOGLE_ROW)
    val phone = start(RetainedDatasetRecord(TEST_GOOGLE_DATASET, guestPendingErase = false))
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
        val phone = start(RetainedDatasetRecord(TEST_GOOGLE_DATASET, guestPendingErase = false))
        phone.fixture.factory.failDeletes = true

        assertNull(phone.erasure.erase().also { runCurrent() }.await())

        val failed = assertIs<TransitionState.Failed>(phone.transitions.state.value)
        assertEquals(TransitionKind.EraseGoogleData, failed.kind)
        assertEquals(RetainedDatasetRecord(TEST_GOOGLE_DATASET, false), phone.record)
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
        val record = RetainedDatasetRecord(TEST_GOOGLE_DATASET, guestPendingErase = false)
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
    val record = RetainedDatasetRecord(TEST_GOOGLE_DATASET, guestPendingErase = false)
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

  private fun TestScope.start(record: RetainedDatasetRecord?): Phone {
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
