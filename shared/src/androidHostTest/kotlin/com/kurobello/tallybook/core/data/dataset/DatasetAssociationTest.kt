package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.sync.CycleControl
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.listedFile
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.oldStamp
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.restamped
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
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
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val ALL_GUEST_ROWS = GUEST_SEED_ROWS + GUEST_USER_ROWS

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetAssociationTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("association").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `an empty Drive and only predefined guest data needs no move`() = runTest {
    val harness = harness().apply { seedGuest(GUEST_SEED_ROWS) }

    assertEquals(AssociationInspection.SeedsOnly, harness.association.inspect())
    assertIs<TransitionState.Idle>(harness.transitions.state.value)
  }

  @Test
  fun `an empty Drive and guest data offers the move with what moves and the email`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    val before = harness.guestRows()

    val inspection = harness.association.inspect()

    assertEquals(
        AssociationInspection.Offer(AssociationCounts(1, 2, 2), "a@example.com", tooLarge = false),
        inspection,
    )
    assertEquals(before, harness.guestRows())
    assertNull(harness.retainedRecord())
  }

  @Test
  fun `guest counts list what a merge brings and change nothing`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    val before = harness.guestRows()

    assertEquals(AssociationCounts(1, 2, 2), harness.association.guestCounts())

    assertEquals(before, harness.guestRows())
    assertIs<TransitionState.Idle>(harness.transitions.state.value)
  }

  @Test
  fun `guest counts of an erased guest are empty and the file is not created again`() = runTest {
    val harness = harness()

    assertEquals(AssociationCounts(0, 0, 0), harness.association.guestCounts())

    assertFalse(harness.fixture.factory.exists(Dataset.Guest))
  }

  @Test
  fun `guest data that could not be backed up is offered as too large`() = runTest {
    val harness = harness(codec = SyncCodec(maxBytes = 50)).apply { seedGuest(ALL_GUEST_ROWS) }

    val inspection = assertIs<AssociationInspection.Offer>(harness.association.inspect())

    assertTrue(inspection.tooLarge)
  }

  @Test
  fun `an account with Tallybook files is never offered a move and nothing changes`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.listedOnly += listedFile("someone-elses-base")
    val before = harness.guestRows()

    assertIs<AssociationInspection.Join>(harness.association.inspect())

    assertEquals(before, harness.guestRows())
    assertNull(harness.retainedRecord())
    assertEquals(Dataset.Guest, harness.fixture.openDataset().orGuest())
  }

  @Test
  fun `a listing error asks to retry without a blocking failure`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.remote.failAlways("list", GoogleApiError.Network)

    assertEquals(AssociationInspection.Retry, harness.association.inspect())
    assertIs<TransitionState.Idle>(harness.transitions.state.value)

    harness.remote.failAlways("list", null)
    assertIs<AssociationInspection.Offer>(harness.association.inspect())
  }

  @Test
  fun `a missing token or link asks to retry`() = runTest {
    val harness = harness().apply { seedGuest(ALL_GUEST_ROWS) }
    harness.client.queue.add(GoogleAccessResult.Failure(GoogleAccessError.Network))
    assertEquals(AssociationInspection.Retry, harness.association.inspect())

    harness.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    assertEquals(AssociationInspection.Retry, harness.association.inspect())
  }

  @Test
  fun `move gives the Google dataset every guest row, stamped, and keeps the guest file`() =
      runTest {
        val harness = harness()
        harness.fixture.controller.open(Dataset.Guest)
        harness.seedGuest(ALL_GUEST_ROWS)
        val before = harness.guestRows()

        assertNotNull(harness.association.move().await())

        val google = assertIs<Dataset.Google>(harness.fixture.openDataset())
        assertEquals(TEST_GOOGLE_DATASET.subject, google.subject)
        val moved = harness.rowsOf(google).associateBy { it.key }
        val expected = before.filterNot { it.key == SYSTEM_CATEGORIA }
        assertEquals(expected.map { it.key }.toSet(), moved.keys)
        expected.forEach { row ->
          val stored = moved.getValue(row.key)
          assertTrue(stored.stamp != ChangeStamp.SEED, "${row.key} keeps SEED")
          assertEquals(
              if (row.stamp == ChangeStamp.SEED) row.restamped(stored.stamp) else row,
              stored,
          )
        }
        val preference = moved.getValue(AggregateKey("dataset_preference", "1")).root
        assertEquals("COP", assertIs<DatasetPreferenceRow>(preference).monedaPrincipal)

        assertEquals(before, harness.guestRows())
        assertTrue(harness.fixture.factory.fileOf(Dataset.Guest).exists())
        assertEquals(
            RetainedRecord(google, guestClaim = GuestClaim.Moved),
            harness.retainedRecord(),
        )
        assertEquals(listOf(Dataset.Guest, google), harness.fixture.bootstrapped)
        assertEquals<List<SyncCheckpoint>>(
            (1..6).map { SyncCheckpoint.AssociationStep(it) },
            harness.reached,
        )
      }

  @Test
  fun `the moved dataset is ready, has no verified base and stages what it restamped`() = runTest {
    val harness = harness()
    harness.seedGuest(ALL_GUEST_ROWS)

    harness.association.move().await()

    val google = assertIs<Dataset.Google>(harness.fixture.openDataset())
    val state = checkNotNull(harness.syncState(google))
    assertEquals(AssociationState.Ready, state.association)
    assertEquals(AssociationCounts(1, 2, 2), state.associationCounts)
    assertNull(state.verifiedBaseFileId)
    assertEquals(google.subject, state.ownerSubject)
    assertEquals(
        setOf(
            AggregateKey("cuenta", "cuenta_efectivo_cop"),
            AggregateKey("dataset_preference", "1"),
            AggregateKey("categoria", "cat-legacy"),
        ),
        harness.outbox(google),
    )
  }

  @Test
  fun `a failure after step 1 leaves the guest open and no building file`() = runTest {
    assertFailureLeavesTheGuest(step = 1)
  }

  @Test
  fun `a failure after step 2 leaves the guest open and no building file`() = runTest {
    assertFailureLeavesTheGuest(step = 2)
  }

  @Test
  fun `a failure after step 3 leaves the guest open and no building file`() = runTest {
    assertFailureLeavesTheGuest(step = 3)
  }

  @Test
  fun `a failure after step 4 leaves the guest open and no building file`() = runTest {
    assertFailureLeavesTheGuest(step = 4)
  }

  @Test
  fun `a failure while copying leaves the guest open and no building file`() = runTest {
    val harness = harness(clock = FailingClock)
    harness.fixture.controller.open(Dataset.Guest)
    harness.seedGuest(ALL_GUEST_ROWS)
    val before = harness.guestRows()

    assertNull(harness.association.move().await())

    harness.assertGuestIntactWithoutNewFile(before)
    assertEquals(
        TransitionState.Failed::class,
        harness.transitions.state.value::class,
    )
  }

  @Test
  fun `a failure after the record was written keeps the dataset and a retry opens it`() = runTest {
    val harness = harness()
    harness.fixture.controller.open(Dataset.Guest)
    harness.seedGuest(ALL_GUEST_ROWS)
    var fail = true
    harness.atCheckpoint = {
      if (it == SyncCheckpoint.AssociationStep(5) && fail) {
        fail = false
        error("killed after step 5")
      }
    }

    assertNull(harness.association.move().await())

    val record = checkNotNull(harness.retainedRecord())
    assertEquals(Dataset.Guest, harness.fixture.openDataset())
    assertEquals(1, harness.newDatabaseFiles().size)
    assertEquals(GuestClaim.Moved, record.guestClaim)

    assertIs<TransitionState.Failed>(harness.transitions.state.value).retry()
    runCurrent()

    assertEquals(record.dataset, harness.fixture.openDataset())
    assertEquals(1, harness.newDatabaseFiles().size)
  }

  @Test
  fun `a second account moves into its own dataset and leaves the first account's record`() =
      runTest {
        val harness = harness()
        harness.seedGuest(ALL_GUEST_ROWS)
        val other = Dataset.Google(TEST_GOOGLE_DATASET.id, "someone-else")
        harness.fixture.retained.retain(other, guestPendingErase = false)

        assertNotNull(harness.association.move().await())

        val state = harness.fixture.retained.current
        assertEquals(RetainedRecord(other, GuestClaim.None), state.recordOf(other.subject))
        val own = assertNotNull(state.recordOf(TEST_GOOGLE_DATASET.subject))
        assertEquals(GuestClaim.Moved, own.guestClaim)
        assertEquals(own.dataset, harness.fixture.openDataset())
      }

  @Test
  fun `a second account cannot move while another account holds the guest claim`() = runTest {
    val harness = harness()
    harness.seedGuest(ALL_GUEST_ROWS)
    val before = harness.guestRows()
    val other = Dataset.Google(TEST_GOOGLE_DATASET.id, "someone-else")
    harness.fixture.retained.retain(other, guestPendingErase = true)

    assertNull(harness.association.move().await())

    assertTrue(harness.newDatabaseFiles().isEmpty())
    assertEquals(before, harness.guestRows())
    assertEquals(Dataset.Guest, harness.fixture.openDataset())
    assertEquals(GuestClaim.Moved, harness.fixture.retained.current.claimed?.guestClaim)
  }

  @Test
  fun `seeds only opens a ready Google dataset without moving the guest`() = runTest {
    val harness = harness()
    harness.fixture.controller.open(Dataset.Guest)
    harness.seedGuest(GUEST_SEED_ROWS)
    val before = harness.guestRows()

    assertNotNull(harness.association.createFromSeeds().await())

    val google = assertIs<Dataset.Google>(harness.fixture.openDataset())
    assertEquals(RetainedRecord(google, guestClaim = GuestClaim.None), harness.retainedRecord())
    assertEquals(AssociationState.Ready, harness.syncState(google)?.association)
    assertEquals(before, harness.guestRows())
  }

  @Test
  fun `merging keeps the newer of two rows and stages what came from the guest`() = runTest {
    val harness = harness()
    val owner = TEST_GOOGLE_DATASET
    harness.fixture.retained.retain(owner, guestPendingErase = false)
    val session = (harness.fixture.controller.open(owner) as DataOutcome.Success).data
    val google = session.scope.get<TallybookDatabase>()
    listOf(
            movimientoAggregate("mov-1", ownStamp(20), descripcion = "google"),
            movimientoAggregate("mov-2", ownStamp(5), descripcion = "google"),
            SyncAggregate.of(DatasetPreferenceRow(1, "USD", ownStamp(1))),
        )
        .forEach(google::upsertAggregateRaw)
    google.syncQueries.deleteAllOutbox()
    harness.seedGuest(
        GUEST_SEED_ROWS +
            listOf(
                movimientoAggregate("mov-1", ownStamp(10), descripcion = "guest"),
                movimientoAggregate("mov-2", ownStamp(30), descripcion = "guest"),
                movimientoAggregate("mov-3", ownStamp(31), descripcion = "guest"),
            )
    )

    assertNotNull(harness.association.mergeGuestInto(owner).await())

    val stored = harness.rowsOf(owner).associateBy { it.key.id }
    assertEquals(ownStamp(20), stored.getValue("mov-1").root.updatedAt)
    assertEquals(ownStamp(30), stored.getValue("mov-2").root.updatedAt)
    assertEquals(ownStamp(31), stored.getValue("mov-3").root.updatedAt)
    assertEquals(
        "USD",
        assertIs<DatasetPreferenceRow>(stored.getValue("1").root).monedaPrincipal,
    )
    assertTrue(stored.getValue("cuenta_efectivo_cop").stamp != ChangeStamp.SEED)
    assertEquals(
        setOf(
            AggregateKey("movimiento", "mov-2"),
            AggregateKey("movimiento", "mov-3"),
            AggregateKey("cuenta", "cuenta_efectivo_cop"),
        ),
        google.syncQueries
            .selectOutboxKeys()
            .executeAsList()
            .map { AggregateKey(it.table_name, it.row_id) }
            .toSet(),
    )
    assertEquals(owner, harness.fixture.openDataset())
    assertEquals(RetainedRecord(owner, guestClaim = GuestClaim.Moved), harness.retainedRecord())
  }

  @Test
  fun `a merge asks for one backup of the moved rows, and none while the dataset is paused`() =
      runTest {
        val harness = harness()
        val owner = TEST_GOOGLE_DATASET
        harness.fixture.retained.retain(owner, guestPendingErase = false)
        val session = (harness.fixture.controller.open(owner) as DataOutcome.Success).data
        val state = SyncStateStore(session.scope.get<TallybookDatabase>(), Dispatchers.Unconfined)
        state.create(owner.subject, AssociationState.Ready)
        var requests = 0
        session.scope.declare<CycleControl>(
            object : CycleControl {
              override suspend fun <T> exclusive(block: suspend () -> T): T = block()

              override fun requestCycle() {
                requests++
              }
            }
        )
        harness.seedGuest(ALL_GUEST_ROWS)

        assertNotNull(harness.association.mergeGuestInto(owner).await())
        assertEquals(1, requests)

        SyncPause.entries.forEach { pause ->
          state.pause(pause)
          assertNotNull(harness.association.mergeGuestInto(owner).await())
          assertEquals(pause, state.current()?.pause)
        }
        assertEquals(1, requests)
      }

  @Test
  fun `guest rows stamped by an old node stay in the outbox and publish until acknowledged`() =
      runTest {
        val harness = harness()
        val owner = TEST_GOOGLE_DATASET
        harness.fixture.retained.retain(owner, guestPendingErase = false)
        val session = (harness.fixture.controller.open(owner) as DataOutcome.Success).data
        val google = session.scope.get<TallybookDatabase>()
        google.syncQueries.deleteAllOutbox()
        val oldRows =
            listOf(
                movimientoAggregate("mov-old-1", oldStamp(40), descripcion = "guest"),
                movimientoAggregate("mov-old-2", oldStamp(41), descripcion = "guest"),
            )
        harness.seedGuest(GUEST_SEED_ROWS + oldRows)

        assertNotNull(harness.association.mergeGuestInto(owner).await())

        val state = SyncStateStore(google, Dispatchers.Unconfined)
        val oldKeys = oldRows.map { it.key }
        assertTrue(state.outboxKeys().containsAll(oldKeys))
        val local = SyncLocalStore(google, state, Dispatchers.Unconfined, OWN_NODE)
        val capture = assertNotNull((local.captureChanges() as DataOutcome.Success).data)
        assertEquals(oldRows, capture.aggregates.filter { it.key in oldKeys })
        assertEquals(
            ChangeStamp.parse(oldStamp(40)),
            capture.outboxKeys.getValue(AggregateKey("movimiento", "mov-old-1")),
        )
        if (state.current() == null) state.create(owner.subject, AssociationState.Ready)
        state.stage(
            StagedFile("change-1", SyncFileKind.Change, Digests("sha", "md5", 10)),
            capture.outboxKeys,
            plan = null,
        )
        state.acknowledgeStaged(Instant.fromEpochMilliseconds(1_800_000_000_000))
        assertEquals(emptyList(), state.outboxKeys())
        assertNull((local.captureChanges() as DataOutcome.Success).data)
      }

  private suspend fun TestScope.assertFailureLeavesTheGuest(step: Int) {
    val harness = harness()
    harness.fixture.controller.open(Dataset.Guest)
    harness.seedGuest(ALL_GUEST_ROWS)
    val before = harness.guestRows()
    harness.atCheckpoint = {
      if (it == SyncCheckpoint.AssociationStep(step)) error("killed after step $step")
    }

    assertNull(harness.association.move().await())

    harness.assertGuestIntactWithoutNewFile(before)
    assertIs<TransitionState.Failed>(harness.transitions.state.value)
  }

  private fun AssociationHarness.assertGuestIntactWithoutNewFile(before: List<SyncAggregate>) {
    assertEquals(Dataset.Guest, fixture.openDataset())
    assertTrue(newDatabaseFiles().isEmpty(), "A building file was left behind")
    assertNull(retainedRecord())
    assertEquals(before, guestRows())
  }

  private fun AssociationHarness.newDatabaseFiles(): List<File> =
      directory.listFiles().orEmpty().filter {
        it.name.startsWith("tallybook-") &&
            it != fixture.factory.fileOf(Dataset.Guest) &&
            !it.name.endsWith("-journal")
      }

  private fun AssociationHarness.retainedRecord(): RetainedRecord? = fixture.retained.only

  private fun AssociationHarness.syncState(dataset: Dataset) =
      withDatabase(dataset) { SyncStateStore(it, Dispatchers.Unconfined).current() }

  private fun AssociationHarness.outbox(dataset: Dataset): Set<AggregateKey> =
      withDatabase(dataset) { db ->
        db.syncQueries
            .selectOutboxKeys()
            .executeAsList()
            .map { AggregateKey(it.table_name, it.row_id) }
            .toSet()
      }

  private fun <T> AssociationHarness.withDatabase(
      dataset: Dataset,
      block: (TallybookDatabase) -> T,
  ): T {
    val driver = fixture.factory.createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }

  private fun TestScope.harness(
      codec: SyncCodec = SyncCodec(),
      clock: ChangeClock? = null,
  ): AssociationHarness {
    val fixture = TransitionsFixture(this, directory).also(fixtures::add)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)
    return if (clock == null) {
      AssociationHarness(fixture, transitions, this, codec)
    } else {
      AssociationHarness(fixture, transitions, this, codec, clock)
    }
  }

  private fun Dataset?.orGuest(): Dataset = this ?: Dataset.Guest

  private object FailingClock : ChangeClock {
    override suspend fun prepare(storedMax: suspend () -> DataOutcome<ChangeStamp?>) =
        DataOutcome.Failure(DataError.InvalidInput("clock"))

    override fun next(): ChangeStamp = error("unused")

    override suspend fun resetTo(now: Instant, floor: ChangeStamp?) = Unit

    override fun observe(stamp: ChangeStamp, bound: Instant): Boolean = false
  }

  private companion object {
    val SYSTEM_CATEGORIA = AggregateKey("categoria", "cat-system")
  }
}
