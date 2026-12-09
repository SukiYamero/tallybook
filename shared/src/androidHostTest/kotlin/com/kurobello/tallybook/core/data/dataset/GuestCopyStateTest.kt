package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private object CopyNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private val SHARED_ROW = movimientoAggregate("mov-shared", ownStamp(1))
private val GUEST_ONLY_ROW = movimientoAggregate("mov-guest-only", ownStamp(2))
private val B_DATASET = Dataset.Google(DatasetId.parse("dataset-b-0001")!!, "subject-B")

@OptIn(ExperimentalCoroutinesApi::class)
class GuestCopyStateTest {
  private lateinit var directory: File
  private lateinit var bed: LocalDataBed
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val google = TEST_GOOGLE_DATASET

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("guest-copy").toFile()
    bed = LocalDataBed(directory)
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  private class World(
      val fixture: TransitionsFixture,
      val eraser: GuestEraser,
      val facts: RetainedFactsReader,
  )

  private fun TestScope.world(): World {
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true)
    fixtures += fixture
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    val storage = AssociationStorage(fixture.controller, fixture.factory, CopyNode, dispatcher)
    val eraser =
        GuestEraser(fixture.retained, fixture.controller, storage, DataFailureReporter.None)
    return World(fixture, eraser, RetainedFactsReader(bed.protectedCopies, eraser))
  }

  private fun record(claim: GuestClaim, marked: Boolean = false) =
      RetainedRecord(google, claim, googleErasePending = marked)

  @Test
  fun `no claim is not pending`() = runTest {
    val world = world()

    assertEquals(GuestCopyState.NotPending, world.eraser.guestCopyState(record(GuestClaim.None)))
  }

  @Test
  fun `a moved claim whose guest holds nothing the dataset lacks is moved`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    write(google, SHARED_ROW)

    assertEquals(GuestCopyState.Moved, world().eraser.guestCopyState(record(GuestClaim.Moved)))
  }

  @Test
  fun `a moved claim whose guest holds an empty file is moved`() = runTest {
    write(Dataset.Guest)
    write(google, SHARED_ROW)

    assertEquals(GuestCopyState.Moved, world().eraser.guestCopyState(record(GuestClaim.Moved)))
  }

  @Test
  fun `a diverged claim is diverged without reading anything`() = runTest {
    assertEquals(
        GuestCopyState.Diverged,
        world().eraser.guestCopyState(record(GuestClaim.Diverged)),
    )
  }

  @Test
  fun `a moved claim whose guest holds data the dataset lacks is diverged`() = runTest {
    write(Dataset.Guest, SHARED_ROW, GUEST_ONLY_ROW)
    write(google, SHARED_ROW)

    assertEquals(GuestCopyState.Diverged, world().eraser.guestCopyState(record(GuestClaim.Moved)))
  }

  @Test
  fun `an unreadable guest or dataset is unknown`() = runTest {
    write(google, SHARED_ROW)
    File(directory, "tallybook-${Dataset.Guest.id}.db").writeText("this is not a database")
    assertEquals(GuestCopyState.Unknown, world().eraser.guestCopyState(record(GuestClaim.Moved)))
  }

  @Test
  fun `an unreadable dataset is unknown`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    File(directory, "tallybook-${google.id}.db").writeText("this is not a database")

    assertEquals(GuestCopyState.Unknown, world().eraser.guestCopyState(record(GuestClaim.Moved)))
  }

  @Test
  fun `a dataset file that is gone is unknown`() = runTest {
    write(Dataset.Guest, SHARED_ROW)

    assertEquals(GuestCopyState.Unknown, world().eraser.guestCopyState(record(GuestClaim.Moved)))
  }

  @Test
  fun `on resume the guest is open and the dataset is read through a private driver`() = runTest {
    write(Dataset.Guest, SHARED_ROW, GUEST_ONLY_ROW)
    write(google, SHARED_ROW)
    val world = world()
    world.fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)

    assertEquals(GuestCopyState.Diverged, world.eraser.guestCopyState(record(GuestClaim.Moved)))

    write(google, SHARED_ROW, GUEST_ONLY_ROW)

    assertEquals(GuestCopyState.Moved, world.eraser.guestCopyState(record(GuestClaim.Moved)))
    assertEquals(Dataset.Guest, world.fixture.openDataset())
  }

  @Test
  fun `another account's dataset being open does not make the claimed dataset unreadable`() =
      runTest {
        write(Dataset.Guest, SHARED_ROW)
        write(google, SHARED_ROW)
        write(B_DATASET, SHARED_ROW)
        val world = world()
        world.fixture.controller.open(B_DATASET, DatasetAccess.Linked)

        assertEquals(GuestCopyState.Moved, world.eraser.guestCopyState(record(GuestClaim.Moved)))
      }

  @Test
  fun `a closing session answers unknown`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    write(google, SHARED_ROW)
    val world = world()
    world.fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    val key = (world.fixture.controller.active.value as ActiveDataset.Open).session.key
    assertTrue(world.fixture.controller.attachShell(key))
    backgroundScope.launch { world.fixture.controller.close() }
    runCurrent()
    assertTrue(world.fixture.controller.active.value is ActiveDataset.Closing)

    assertEquals(GuestCopyState.Unknown, world.eraser.guestCopyState(record(GuestClaim.Moved)))

    world.fixture.controller.releaseShell(key)
    runCurrent()
  }

  @Test
  fun `the guest is not erased while the claiming record carries the marker`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    write(google, SHARED_ROW) { database ->
      database.syncQueries.updateVerifiedBase("base-1")
      database.syncQueries.deleteAllOutbox()
    }
    val world = world()
    val marked = record(GuestClaim.Moved, marked = true)
    world.fixture.retained.set(marked)

    world.eraser.eraseIfBackedUp()

    assertTrue(world.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(marked, world.fixture.retained.only)
    assertFalse(world.eraser.hasPendingErase())

    world.fixture.retained.set(record(GuestClaim.Moved))
    world.eraser.eraseIfBackedUp()

    assertFalse(world.fixture.factory.fileOf(Dataset.Guest).exists())
  }

  @Test
  fun `the facts name this account's protected copies and its guest copy only`() = runTest {
    write(Dataset.Guest, SHARED_ROW, GUEST_ONLY_ROW)
    write(google, SHARED_ROW)
    val world = world()

    assertEquals(
        RetainedFacts(hasProtectedCopy = false, guestCopy = GuestCopyState.Diverged),
        world.facts.read(record(GuestClaim.Moved)),
    )

    bed.saveCopy(B_DATASET)
    assertFalse(world.facts.read(record(GuestClaim.None)).hasProtectedCopy)

    bed.saveCopy(google)
    assertEquals(
        RetainedFacts(hasProtectedCopy = true, guestCopy = GuestCopyState.NotPending),
        world.facts.read(record(GuestClaim.None)),
    )
    assertTrue(bed.copiesOf(B_DATASET.subject).size == 1)
  }

  private fun write(
      dataset: Dataset,
      vararg rows: SyncAggregate,
      extra: (TallybookDatabase) -> Unit = {},
  ) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      val database = TallybookDatabase(driver)
      if (
          dataset is Dataset.Google &&
              SyncStateStore(database, Dispatchers.Unconfined).current() == null
      ) {
        val store = SyncStateStore(database, Dispatchers.Unconfined)
        database.transaction {
          with(store) { this@transaction.create(dataset.subject, AssociationState.Ready) }
        }
        database.syncQueries.deleteAllOutbox()
      }
      rows.forEach { database.upsertAggregateRaw(it) }
      extra(database)
    } finally {
      driver.close()
    }
  }
}
