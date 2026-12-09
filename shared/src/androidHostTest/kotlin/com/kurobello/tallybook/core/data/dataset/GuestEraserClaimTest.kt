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
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

private object CopyNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private val SHARED_ROW = movimientoAggregate("mov-shared", ownStamp(1))
private val GUEST_ONLY_ROW = movimientoAggregate("mov-guest-only", ownStamp(2))

@OptIn(ExperimentalCoroutinesApi::class)
class GuestEraserClaimTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val google = TEST_GOOGLE_DATASET

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("guest-claim").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  private class World(val fixture: TransitionsFixture, val eraser: GuestEraser)

  private fun TestScope.world(): World {
    val fixture = TransitionsFixture(this, directory, requireGoogleFile = true)
    fixtures += fixture
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    val storage = AssociationStorage(fixture.controller, fixture.factory, CopyNode, dispatcher)
    val eraser =
        GuestEraser(fixture.retained, fixture.controller, storage, DataFailureReporter.None)
    return World(fixture, eraser)
  }

  private fun record(claim: GuestClaim, marked: Boolean = false) =
      RetainedRecord(google, claim, googleErasePending = TEST_ERASE_PLAN.takeIf { marked })

  private fun backedUpGoogle(vararg rows: SyncAggregate) =
      write(google, *rows) { database ->
        database.syncQueries.updateVerifiedBase("base-1")
        database.syncQueries.deleteAllOutbox()
      }

  @Test
  fun `a verified first base deletes the guest and releases the claim`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    backedUpGoogle(SHARED_ROW)
    val world = world()
    world.fixture.retained.set(record(GuestClaim.Moved))

    world.eraser.eraseIfBackedUp()

    assertFalse(world.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(record(GuestClaim.None), world.fixture.retained.only)
  }

  @Test
  fun `a guest that holds more than the dataset is kept and the claim is released`() = runTest {
    write(Dataset.Guest, SHARED_ROW, GUEST_ONLY_ROW)
    backedUpGoogle(SHARED_ROW)
    val world = world()
    world.fixture.retained.set(record(GuestClaim.Moved))
    val before = world.fixture.factory.fileOf(Dataset.Guest).readBytes()

    world.eraser.eraseIfBackedUp()

    assertContentEquals(before, world.fixture.factory.fileOf(Dataset.Guest).readBytes())
    assertEquals(record(GuestClaim.None), world.fixture.retained.only)
  }

  @Test
  fun `a first base that is not verified keeps the guest and the claim`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    write(google, SHARED_ROW)
    val world = world()
    world.fixture.retained.set(record(GuestClaim.Moved))

    world.eraser.eraseIfBackedUp()

    assertTrue(world.fixture.factory.fileOf(Dataset.Guest).exists())
    assertEquals(record(GuestClaim.Moved), world.fixture.retained.only)
  }

  @Test
  fun `the guest is not erased while the claiming record carries the marker`() = runTest {
    write(Dataset.Guest, SHARED_ROW)
    backedUpGoogle(SHARED_ROW)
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
  fun `an erase is pending only while a moved claim is held`() = runTest {
    val world = world()

    world.fixture.retained.set(record(GuestClaim.Moved))
    assertTrue(world.eraser.hasPendingErase())

    world.fixture.retained.set(record(GuestClaim.None))
    assertFalse(world.eraser.hasPendingErase())
  }

  @Test
  fun `the claim has no diverged state`() {
    assertEquals(listOf("None", "Moved"), GuestClaim.entries.map { it.name })
  }

  @Test
  fun `no shipped source mentions the removed claim machinery`() {
    val removed =
        Regex(
            "GuestClaim\\.Diverged|markGuestDiverged|GuestCopyState|RetainedFacts|LocalEraseRefusal"
        )
    val offenders =
        File("src/commonMain/kotlin")
            .walkTopDown()
            .filter { it.extension == "kt" && removed.containsMatchIn(it.readText()) }
            .map { it.name }
            .toList()

    assertEquals(emptyList(), offenders)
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
