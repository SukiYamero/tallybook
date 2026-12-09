package com.kurobello.tallybook.core.data.dataset

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")
private val LINK_B = AccountLink.Google(ACCOUNT_B)
private val DATASET_A = TEST_GOOGLE_DATASET
private val DATASET_B = Dataset.Google(DatasetId.parse("dataset-b-0001")!!, ACCOUNT_B.subject)
private val ROW_A = movimientoAggregate("mov-a", ownStamp(1))
private val ROW_B = movimientoAggregate("mov-b", ownStamp(2))

private fun recordOf(
    dataset: Dataset.Google,
    claim: GuestClaim = GuestClaim.None,
    erasePending: Boolean = false,
) = RetainedRecord(dataset, claim, googleErasePending = TEST_ERASE_PLAN.takeIf { erasePending })

private fun stateOf(vararg records: RetainedRecord) = RetainedState(records.toList())

@OptIn(ExperimentalCoroutinesApi::class)
class MultiAccountTransitionsTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("access").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    beds.forEach { it.fixture.close() }
    directory.deleteRecursively()
  }

  // ---- signing out --------------------------------------------------------------------------

  @Test
  fun `signing out opens the guest and leaves the account's file hidden and untouched`() = runTest {
    seed(DATASET_A, ROW_A)
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(DATASET_A, fixture.openDataset())
    val seen = recordStates(transitions)
    val bytesBefore = fileBytes(DATASET_A)

    fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertTrue(TransitionState.Working(TransitionKind.SignOut) in seen)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
    assertTrue(fixture.factory.driversOf(DATASET_A).all { it.isClosed })
    assertEquals(bytesBefore.toList(), fileBytes(DATASET_A).toList())
    assertEquals(listOf(recordOf(DATASET_A)), fixture.retained.current.records)
    assertEquals(1, fixture.bootstrapped.count { it == DATASET_A })
  }

  @Test
  fun `signing in again with the same account resumes its dataset with its rows`() = runTest {
    seed(DATASET_A, ROW_A)
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
    runCurrent()

    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    runCurrent()

    assertEquals(DATASET_A, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGoogle(DATASET_A, false)),
        transitions.state.value,
    )
    assertEquals(listOf(ROW_A), rowsOf(DATASET_A))
    assertEquals(listOf(recordOf(DATASET_A)), fixture.retained.current.records)
  }

  @Test
  fun `with two accounts a sign-out opens neither dataset and each sign-in opens its own`() =
      runTest {
        seed(DATASET_A, ROW_A)
        seed(DATASET_B, ROW_B)
        val fixture = fixture()
        fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B)))
        fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        val transitions = fixture.transitions(backgroundScope)
        transitions.start()
        runCurrent()
        assertEquals(DATASET_A, fixture.openDataset())

        fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
        runCurrent()
        assertEquals(Dataset.Guest, fixture.openDataset())

        fixture.links.state.value = DataOutcome.Success(LINK_B)
        runCurrent()
        assertEquals(DATASET_B, fixture.openDataset())

        fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
        runCurrent()
        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(listOf(ROW_A), rowsOf(DATASET_A))
        assertEquals(listOf(ROW_B), rowsOf(DATASET_B))
      }

  @Test
  fun `an account without a dataset signs out to the guest and no dataset opens behind it`() =
      runTest {
        val fixture = fixture()
        fixture.linkGoogleWithRecord()
        val transitions = fixture.transitions(backgroundScope)
        val harness = AssociationHarness(fixture, transitions, this)
        transitions.start()
        runCurrent()

        fixture.links.state.value = DataOutcome.Success(LINK_B)
        runCurrent()
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
            transitions.state.value,
        )

        fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
        runCurrent()

        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(1, fixture.bootstrapped.count { it == DATASET_A })

        fixture.links.state.value = DataOutcome.Success(LINK_B)
        runCurrent()
        assertNotNull(harness.association.createFromSeeds().await())
        runCurrent()
        val created = fixture.retained.current.recordOf(ACCOUNT_B.subject)!!.dataset
        assertEquals(created, fixture.openDataset())

        fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
        runCurrent()

        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(1, fixture.bootstrapped.count { it == DATASET_A })
      }

  // ---- several accounts --------------------------------------------------------------------

  @Test
  fun `linking B while A's data waits leaves A untouched and A resumes publishing its edit`() =
      runTest {
        seed(DATASET_A, ROW_A)
        markReady(DATASET_A)
        val bed = JoinTestBed(this, directory, recordOf(DATASET_A)).also { beds += it }
        bed.start()
        assertEquals(DATASET_A, bed.fixture.openDataset())
        writeUserRow(openSession(bed.fixture))
        bed.fixture.links.state.value = DataOutcome.Success(LINK_B)
        runCurrent()
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
            bed.transitions.state.value,
        )
        val bytesBefore = fileBytes(DATASET_A)
        val outboxBefore = bed.outbox(DATASET_A)
        val recordBefore = bed.fixture.retained.current.recordOf(DATASET_A.subject)
        assertTrue(AggregateKey("cuenta", "cue-unsent") in outboxBefore)

        assertNotNull(bed.association.createFromSeeds().await())
        runCurrent()
        val datasetB = bed.fixture.retained.current.recordOf(ACCOUNT_B.subject)!!.dataset
        assertEquals(datasetB, bed.fixture.openDataset())
        bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
        runCurrent()
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        val bytesOfB = fileBytes(datasetB)
        bed.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        runCurrent()

        val session = openSession(bed.fixture)
        assertEquals(DATASET_A, session.dataset)
        assertEquals(bytesBefore.toList(), fileBytes(DATASET_A).toList())
        assertEquals(outboxBefore, bed.outbox(DATASET_A))
        assertEquals(recordBefore, bed.fixture.retained.current.recordOf(DATASET_A.subject))
        assertEquals(bytesOfB.toList(), fileBytes(datasetB).toList())
        val published = bed.publishPending()
        assertEquals(outboxBefore, published.map { it.key }.toSet())
        assertTrue(bed.remote.log.isEmpty())
      }

  @Test
  fun `signing in as B with B's own record opens it and never lists Drive`() = runTest {
    seed(DATASET_A, ROW_A)
    seed(DATASET_B, ROW_B)
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B)))
    bed.fixture.links.state.value = DataOutcome.Success(LINK_B)

    bed.start()

    assertEquals(DATASET_B, bed.fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGoogle(DATASET_B, false)),
        bed.transitions.state.value,
    )
    assertTrue(bed.remote.log.isEmpty())
  }

  // ---- a retained file that is gone --------------------------------------------------------

  @Test
  fun `with two records A's missing file reports A and the retry clears only A's record`() =
      runTest {
        seed(DATASET_B, ROW_B)
        val bBytes = fileBytes(DATASET_B)
        val fixture = fixture(requireGoogleFile = true)
        fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B)))
        fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        val transitions = fixture.transitions(backgroundScope)
        transitions.start()
        runCurrent()
        val idle = assertIs<TransitionState.Idle>(transitions.state.value)
        assertEquals(
            StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(DATASET_A)),
            idle.selection,
        )

        transitions.retrySelection()
        runCurrent()

        assertEquals(listOf(recordOf(DATASET_B)), fixture.retained.current.records)
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
            transitions.state.value,
        )
        assertEquals(bBytes.toList(), fileBytes(DATASET_B).toList())
      }

  @Test
  fun `the retry refuses a marked record and a record whose file came back`() = runTest {
    val fixture = fixture(requireGoogleFile = true)
    fixture.retained.set(stateOf(recordOf(DATASET_A, erasePending = true)))
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()

    transitions.retrySelection()
    runCurrent()

    assertEquals(listOf(recordOf(DATASET_A, erasePending = true)), fixture.retained.current.records)
    assertEquals(
        StartupSelection.ErasePending(DATASET_A),
        assertIs<TransitionState.Idle>(transitions.state.value).selection,
    )

    fixture.retained.set(stateOf(recordOf(DATASET_A)))
    runCurrent()
    seed(DATASET_A, ROW_A)

    transitions.retrySelection()
    runCurrent()

    assertEquals(listOf(recordOf(DATASET_A)), fixture.retained.current.records)
    assertEquals(DATASET_A, fixture.openDataset())
  }

  // ---- guest claim -------------------------------------------------------------------------

  @Test
  fun `the linked account is offered the merge only while no claim is held`() = runTest {
    listOf(GuestClaim.Moved to false, GuestClaim.None to true).forEach { (claim, offered) ->
      val fixture = fixture()
      fixture.guestHasUserData = { DataOutcome.Success(true) }
      fixture.retained.set(recordOf(DATASET_A, claim))
      fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
      val transitions = fixture.transitions(backgroundScope)

      transitions.start()
      runCurrent()

      assertEquals(
          TransitionState.Idle(StartupSelection.OpenGoogle(DATASET_A, offered)),
          transitions.state.value,
          "$claim",
      )
    }
  }

  @Test
  fun `a claim of another account from an earlier build is released at startup so the guest data is offered`() =
      runTest {
        seed(DATASET_A, ROW_A)
        val bed = JoinTestBed(this, directory).also { beds += it }
        val guestRows = bed.guest(GUEST_USER_ROWS)
        bed.fixture.retained.set(
            stateOf(recordOf(DATASET_B, GuestClaim.Moved), recordOf(DATASET_A))
        )

        bed.start()

        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGoogle(DATASET_A, offerMergeGuest = true)),
            bed.transitions.state.value,
        )
        assertEquals(GuestClaim.None, claimOf(bed, DATASET_B))
        assertEquals(guestRows, bed.rowsOf(Dataset.Guest))
      }

  @Test
  fun `another account's claim suppresses the merge offer of the linked one`() = runTest {
    seed(DATASET_A, ROW_A)
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B), recordOf(DATASET_A)))
    bed.guest(GUEST_USER_ROWS)
    bed.start()

    bed.fixture.retained.set(stateOf(recordOf(DATASET_B, GuestClaim.Moved), recordOf(DATASET_A)))
    runCurrent()

    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGoogle(DATASET_A, offerMergeGuest = false)),
        bed.transitions.state.value,
    )
  }

  @Test
  fun `while another account holds the claim create and merge leave the guest alone`() = runTest {
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B)))
    val guestRows = bed.guest(GUEST_USER_ROWS)
    bed.start()
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B, GuestClaim.Moved)))

    assertEquals(AssociationInspection.SeedsOnly, bed.association.inspect())
    assertNotNull(bed.association.createFromSeeds().await())
    runCurrent()
    val created = bed.fixture.retained.current.recordOf(DATASET_A.subject)!!.dataset
    assertEquals(created, bed.fixture.openDataset())

    assertNull(bed.association.mergeGuestInto(created).await())
    runCurrent()

    assertEquals(guestRows, bed.rowsOf(Dataset.Guest))
    assertTrue(bed.rowsOf(created).none { it.key in guestRows.map(SyncAggregate::key) })
    assertEquals(GuestClaim.None, claimOf(bed, DATASET_A))
    assertEquals(GuestClaim.Moved, claimOf(bed, DATASET_B))
  }

  @Test
  fun `while another account holds the claim a join builds from Drive alone`() = runTest {
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.drive.standardDataset()
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B)))
    val guestRows = bed.guest(GUEST_USER_ROWS)
    bed.start()
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B, GuestClaim.Moved)))

    val inspection = assertIs<AssociationInspection.Join>(bed.association.inspect())
    assertNull(inspection.guestCounts)
    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
    runCurrent()

    assertEquals(guestRows, bed.rowsOf(Dataset.Guest))
    val joined = bed.rowsOf(DRIVE_DATASET).map { it.key }.toSet()
    assertTrue(joined.intersect(guestRows.map { it.key }.toSet()).isEmpty())
    assertEquals(GuestClaim.None, claimOf(bed, DATASET_A))
    assertEquals(GuestClaim.Moved, claimOf(bed, DATASET_B))
  }

  @Test
  fun `without a claim the guest data is offered`() = runTest {
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.drive.standardDataset()
    bed.guest(GUEST_USER_ROWS)
    bed.start()

    val inspection = assertIs<AssociationInspection.Join>(bed.association.inspect())

    assertNotNull(inspection.guestCounts)
  }

  // ---- helpers -----------------------------------------------------------------------------

  private val beds = mutableListOf<JoinTestBed>()

  private fun claimOf(bed: JoinTestBed, dataset: Dataset.Google): GuestClaim =
      bed.fixture.retained.current.recordOf(dataset.subject)!!.guestClaim

  private fun TestScope.fixture(requireGoogleFile: Boolean = false): TransitionsFixture =
      TransitionsFixture(this, directory, requireGoogleFile = requireGoogleFile).also(fixtures::add)

  private fun openSession(fixture: TransitionsFixture): DatasetSession =
      (fixture.controller.active.value as ActiveDataset.Open).session

  private fun TestScope.recordStates(transitions: DatasetTransitions): List<TransitionState> {
    val seen = mutableListOf<TransitionState>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      transitions.state.collect { seen += it }
    }
    return seen
  }

  private fun seed(dataset: Dataset, row: SyncAggregate) =
      withFile(dataset) { it.upsertAggregateRaw(row) }

  private suspend fun markReady(dataset: Dataset.Google) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      SyncStateStore(TallybookDatabase(driver), Dispatchers.Unconfined)
          .create(dataset.subject, AssociationState.Ready)
    } finally {
      driver.close()
    }
  }

  private fun rowsOf(dataset: Dataset): List<SyncAggregate> =
      withFile(dataset) { it.selectAllAggregates() }

  private fun outboxOf(dataset: Dataset): Set<AggregateKey> =
      withFile(dataset) { database ->
        database.syncQueries
            .selectOutboxKeys()
            .executeAsList()
            .map { AggregateKey(it.table_name, it.row_id) }
            .toSet()
      }

  private fun fileBytes(dataset: Dataset): ByteArray =
      FileDatabaseDriverFactory(directory).fileOf(dataset).readBytes()

  // A normal user row: its trigger enqueues the outbox key a later linked cycle publishes.
  private fun writeUserRow(session: DatasetSession) {
    val stamp = ownStamp(9)
    session.scope
        .get<SqlDriver>()
        .execute(
            null,
            "INSERT INTO cuenta(id, nombre, tipo, moneda, dia_corte, color, created_at, " +
                "updated_at) VALUES ('cue-unsent', 'Nequi', 'BANCO', 'COP', NULL, 'blue', " +
                "'2026-01-01T00:00:00Z', '$stamp')",
            0,
        )
  }

  private fun <T> withFile(dataset: Dataset, block: (TallybookDatabase) -> T): T {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }
}
