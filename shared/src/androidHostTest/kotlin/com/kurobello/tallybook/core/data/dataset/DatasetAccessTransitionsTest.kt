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
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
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
import kotlin.test.assertFalse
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
) = RetainedRecord(dataset, claim, googleErasePending = erasePending)

private fun stateOf(vararg records: RetainedRecord, last: Dataset.Google?) =
    RetainedState(records.toList(), last?.subject)

@OptIn(ExperimentalCoroutinesApi::class)
class DatasetAccessTransitionsTest {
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

  // ---- the setting while signed out --------------------------------------------------------

  @Test
  fun `signing out with the setting on reopens the last dataset signed out with its rows`() =
      runTest {
        seed(DATASET_A, ROW_A)
        val fixture = fixture()
        fixture.localAccess.state.value = DataOutcome.Success(true)
        fixture.linkGoogleWithRecord()
        val transitions = fixture.transitions(backgroundScope)
        transitions.start()
        runCurrent()
        val linked = openSession(fixture)
        assertEquals(DatasetAccess.Linked, linked.access)
        val seen = recordStates(transitions)

        fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        runCurrent()

        val session = openSession(fixture)
        assertEquals(DATASET_A, session.dataset)
        assertEquals(DatasetAccess.SignedOut, session.access)
        assertTrue(TransitionState.Working(TransitionKind.SignOut) in seen)
        assertEquals(
            TransitionState.Idle(
                StartupSelection.OpenGoogle(DATASET_A, DatasetAccess.SignedOut, false)
            ),
            transitions.state.value,
        )
        assertEquals(listOf(ROW_A), rowsOf(DATASET_A))
        assertEquals(1, fixture.factory.driversOf(DATASET_A).count { !it.isClosed })
      }

  @Test
  fun `signing out with the setting off opens the guest and leaves the Google file untouched`() =
      runTest {
        seed(DATASET_A, ROW_A)
        val fixture = fixture()
        fixture.linkGoogleWithRecord()
        val transitions = fixture.transitions(backgroundScope)
        transitions.start()
        runCurrent()

        fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        runCurrent()

        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(listOf(ROW_A), rowsOf(DATASET_A))
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
            transitions.state.value,
        )
      }

  @Test
  fun `with two accounts the setting reopens only the one that was active`() = runTest {
    seed(DATASET_A, ROW_A)
    seed(DATASET_B, ROW_B)
    val fixture = fixture()
    fixture.localAccess.state.value = DataOutcome.Success(true)
    fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B), last = DATASET_B))
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(DATASET_A, fixture.openDataset())

    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    runCurrent()

    assertEquals(DATASET_A, fixture.openDataset())
    assertEquals(DatasetAccess.SignedOut, openSession(fixture).access)
    assertEquals(DATASET_A.subject, fixture.retained.current.lastActive)

    fixture.links.state.value = DataOutcome.Success(LINK_B)
    runCurrent()
    assertEquals(DATASET_B, fixture.openDataset())

    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    runCurrent()

    assertEquals(DATASET_B, fixture.openDataset())
    assertEquals(DatasetAccess.SignedOut, openSession(fixture).access)
  }

  @Test
  fun `toggling the setting while signed out switches both ways`() = runTest {
    seed(DATASET_A, ROW_A)
    val fixture = fixture()
    fixture.retained.set(recordOf(DATASET_A))
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(Dataset.Guest, fixture.openDataset())

    fixture.localAccess.set(true)
    runCurrent()
    assertEquals(DATASET_A, fixture.openDataset())
    assertEquals(DatasetAccess.SignedOut, openSession(fixture).access)

    fixture.localAccess.set(false)
    runCurrent()
    assertEquals(Dataset.Guest, fixture.openDataset())
    assertTrue(fixture.factory.driversOf(DATASET_A).all { it.isClosed })
  }

  @Test
  fun `a write made signed out waits in the outbox and survives closing and reopening`() = runTest {
    val fixture = fixture()
    fixture.localAccess.state.value = DataOutcome.Success(true)
    fixture.retained.set(recordOf(DATASET_A))
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    assertEquals(DatasetAccess.SignedOut, openSession(fixture).access)

    writeUserRow(openSession(fixture))
    fixture.localAccess.set(false)
    runCurrent()
    assertEquals(Dataset.Guest, fixture.openDataset())
    fixture.localAccess.set(true)
    runCurrent()

    assertEquals(setOf(AggregateKey("cuenta", "cue-signed-out")), outboxOf(DATASET_A))
    assertEquals(DATASET_A, fixture.openDataset())
  }

  @Test
  fun `a broken setting never blocks a linked device`() = runTest {
    seed(DATASET_A, ROW_A)
    val fixture = fixture()
    fixture.localAccess.failReads()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(DATASET_A, fixture.openDataset())
    assertEquals(DatasetAccess.Linked, openSession(fixture).access)
  }

  @Test
  fun `a broken setting signed out reports the error and opens the guest`() = runTest {
    val fixture = fixture()
    fixture.localAccess.failReads()
    fixture.retained.set(recordOf(DATASET_A))
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    val idle = assertIs<TransitionState.Idle>(transitions.state.value)
    assertIs<StartupSelection.GuestWithError>(idle.selection)
  }

  @Test
  fun `signing out and turning the setting off at once lands on the guest`() = runTest {
    val fixture = fixture()
    fixture.localAccess.state.value = DataOutcome.Success(true)
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()

    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    fixture.localAccess.set(false)
    runCurrent()

    assertEquals(Dataset.Guest, fixture.openDataset())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
  }

  // ---- last mirrors the linked account -----------------------------------------------------

  @Test
  fun `last follows the linked account so an account without a dataset signs out to the guest`() =
      runTest {
        val fixture = fixture()
        fixture.localAccess.state.value = DataOutcome.Success(true)
        fixture.linkGoogleWithRecord()
        val transitions = fixture.transitions(backgroundScope)
        val harness = AssociationHarness(fixture, transitions, this)
        transitions.start()
        runCurrent()
        assertEquals(DATASET_A.subject, fixture.retained.current.lastActive)

        fixture.links.state.value = DataOutcome.Success(LINK_B)
        runCurrent()
        assertNull(fixture.retained.current.lastActive)
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = true)),
            transitions.state.value,
        )

        fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        runCurrent()

        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(1, fixture.bootstrapped.count { it == DATASET_A })

        fixture.links.state.value = DataOutcome.Success(LINK_B)
        runCurrent()
        assertNotNull(harness.association.createFromSeeds().await())
        runCurrent()
        val created = fixture.retained.current.recordOf(ACCOUNT_B.subject)!!.dataset
        assertEquals(created.subject, fixture.retained.current.lastActive)

        fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        runCurrent()

        assertEquals(created, fixture.openDataset())
        assertEquals(DatasetAccess.SignedOut, openSession(fixture).access)
      }

  @Test
  fun `last is written only when it differs`() = runTest {
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()
    transitions.retrySelection()
    runCurrent()

    assertEquals(0, fixture.retained.setLastActiveCalls)
  }

  @Test
  fun `a failed write of last never fails or delays the open`() = runTest {
    val fixture = fixture()
    fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B), last = DATASET_B))
    fixture.retained.failSetLastActive = true
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(DATASET_A, fixture.openDataset())
    assertEquals(DatasetAccess.Linked, openSession(fixture).access)
    assertTrue(fixture.retained.setLastActiveCalls > 0)
    assertEquals(DATASET_B.subject, fixture.retained.current.lastActive)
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
        assertTrue(AggregateKey("cuenta", "cue-signed-out") in outboxBefore)

        assertNotNull(bed.association.createFromSeeds().await())
        runCurrent()
        val datasetB = bed.fixture.retained.current.recordOf(ACCOUNT_B.subject)!!.dataset
        assertEquals(datasetB, bed.fixture.openDataset())
        bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        runCurrent()
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        val bytesOfB = fileBytes(datasetB)
        bed.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        runCurrent()

        val session = openSession(bed.fixture)
        assertEquals(DATASET_A, session.dataset)
        assertEquals(DatasetAccess.Linked, session.access)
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
    bed.fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B), last = DATASET_A))
    bed.fixture.links.state.value = DataOutcome.Success(LINK_B)

    bed.start()

    assertEquals(DATASET_B, bed.fixture.openDataset())
    assertEquals(DatasetAccess.Linked, openSession(bed.fixture).access)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGoogle(DATASET_B, DatasetAccess.Linked, false)),
        bed.transitions.state.value,
    )
    assertTrue(bed.remote.log.isEmpty())
    assertEquals(DATASET_B.subject, bed.fixture.retained.current.lastActive)
  }

  // ---- a retained file that is gone --------------------------------------------------------

  @Test
  fun `with two records A's missing file reports A and the retry clears only A's record`() =
      runTest {
        seed(DATASET_B, ROW_B)
        val bBytes = fileBytes(DATASET_B)
        val fixture = fixture(requireGoogleFile = true)
        fixture.retained.set(stateOf(recordOf(DATASET_A), recordOf(DATASET_B), last = DATASET_A))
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
    fixture.retained.set(stateOf(recordOf(DATASET_A, erasePending = true), last = DATASET_A))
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

    fixture.retained.set(stateOf(recordOf(DATASET_A), last = DATASET_A))
    runCurrent()
    seed(DATASET_A, ROW_A)

    transitions.retrySelection()
    runCurrent()

    assertEquals(listOf(recordOf(DATASET_A)), fixture.retained.current.records)
    assertEquals(DATASET_A, fixture.openDataset())
  }

  @Test
  fun `a signed-out dataset whose file is gone reports it and never opens an empty one`() =
      runTest {
        val fixture = fixture(requireGoogleFile = true)
        fixture.localAccess.state.value = DataOutcome.Success(true)
        fixture.retained.set(recordOf(DATASET_A))
        fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
        val transitions = fixture.transitions(backgroundScope)

        transitions.start()
        runCurrent()

        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(
            TransitionState.Idle(
                StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(DATASET_A))
            ),
            transitions.state.value,
        )
        assertFalse(fixture.factory.exists(DATASET_A))
      }

  // ---- guest claim -------------------------------------------------------------------------

  @Test
  fun `the claimant is offered the merge only while its claim diverged`() = runTest {
    listOf(GuestClaim.Moved to false, GuestClaim.Diverged to true, GuestClaim.None to true)
        .forEach { (claim, offered) ->
          val fixture = fixture()
          fixture.guestHasUserData = { DataOutcome.Success(true) }
          fixture.retained.set(recordOf(DATASET_A, claim))
          fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
          val transitions = fixture.transitions(backgroundScope)

          transitions.start()
          runCurrent()

          assertEquals(
              TransitionState.Idle(
                  StartupSelection.OpenGoogle(DATASET_A, DatasetAccess.Linked, offered)
              ),
              transitions.state.value,
              "$claim",
          )
        }
  }

  @Test
  fun `another account's claim suppresses the merge offer of the linked one`() = runTest {
    seed(DATASET_A, ROW_A)
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.fixture.retained.set(
        stateOf(recordOf(DATASET_B, GuestClaim.Moved), recordOf(DATASET_A), last = DATASET_B)
    )
    bed.guest(GUEST_USER_ROWS)

    bed.start()

    assertEquals(
        TransitionState.Idle(
            StartupSelection.OpenGoogle(
                DATASET_A,
                DatasetAccess.Linked,
                offerMergeGuest = false,
                guestClaimedByAnother = true,
            )
        ),
        bed.transitions.state.value,
    )
  }

  @Test
  fun `while another account holds the claim create and merge leave the guest alone`() = runTest {
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B, GuestClaim.Moved), last = DATASET_B))
    val guestRows = bed.guest(GUEST_USER_ROWS)
    bed.start()

    assertEquals(
        AssociationInspection.SeedsOnly(guestClaimedByAnother = true),
        bed.association.inspect(),
    )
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
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B, GuestClaim.Moved), last = DATASET_B))
    val guestRows = bed.guest(GUEST_USER_ROWS)
    bed.start()

    val inspection = assertIs<AssociationInspection.Join>(bed.association.inspect())
    assertNull(inspection.guestCounts)
    assertTrue(inspection.guestClaimedByAnother)
    assertNotNull(bed.association.join(DRIVE_DATASET.id).await())
    runCurrent()

    assertEquals(guestRows, bed.rowsOf(Dataset.Guest))
    val joined = bed.rowsOf(DRIVE_DATASET).map { it.key }.toSet()
    assertTrue(joined.intersect(guestRows.map { it.key }.toSet()).isEmpty())
    assertEquals(GuestClaim.None, claimOf(bed, DATASET_A))
    assertEquals(GuestClaim.Moved, claimOf(bed, DATASET_B))
  }

  @Test
  fun `another account's claim is reported only when the guest has user data`() = runTest {
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.drive.standardDataset()
    bed.fixture.retained.set(stateOf(recordOf(DATASET_B, GuestClaim.Diverged), last = DATASET_B))
    bed.guest(GUEST_SEED_ROWS)
    bed.start()

    val inspection = assertIs<AssociationInspection.Join>(bed.association.inspect())

    assertNull(inspection.guestCounts)
    assertFalse(inspection.guestClaimedByAnother)
  }

  @Test
  fun `without a claim the guest data is offered and nothing is reported`() = runTest {
    val bed = JoinTestBed(this, directory).also { beds += it }
    bed.drive.standardDataset()
    bed.guest(GUEST_USER_ROWS)
    bed.start()

    val inspection = assertIs<AssociationInspection.Join>(bed.association.inspect())

    assertNotNull(inspection.guestCounts)
    assertFalse(inspection.guestClaimedByAnother)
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
                "updated_at) VALUES ('cue-signed-out', 'Nequi', 'BANCO', 'COP', NULL, 'blue', " +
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
