package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private object PendingNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private object PendingScope : TransitionScope {
  override fun reportProgress(fraction: Float?) = Unit

  override fun onFailure(cleanup: suspend () -> Unit) = Unit
}

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")
private val LINK_B = AccountLink.Google(ACCOUNT_B)
private val DATASET_A = TEST_GOOGLE_DATASET
private val DATASET_B = Dataset.Google(DatasetId.parse("dataset-b-0001")!!, ACCOUNT_B.subject)
private val MARKED_A = RetainedRecord(DATASET_A, GuestClaim.None, googleErasePending = true)
private val RECORD_B = RetainedRecord(DATASET_B, GuestClaim.None)

private class RecordingFailureReporter : DataFailureReporter {
  val failures = mutableListOf<DataOperation>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += operation
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ErasePendingTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val beds = mutableListOf<JoinTestBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("erase-pending").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    beds.forEach { it.fixture.close() }
    directory.deleteRecursively()
  }

  // ---- the open choke point ----------------------------------------------------------------

  @Test
  fun `a marked account is refused by open and ensureOpen for every access and no scope is made`() =
      runTest {
        val fixture = fixture(RetainedState(listOf(MARKED_A, RECORD_B), DATASET_A.subject))

        DatasetAccess.entries.forEach { access ->
          assertErasePending(fixture.controller.open(DATASET_A, access))
          assertErasePending(fixture.controller.ensureOpen(DATASET_A, access))
        }

        assertTrue(fixture.bootstrapped.isEmpty())
        assertEquals(ActiveDataset.None, fixture.controller.active.value)
      }

  @Test
  fun `another account and the guest open while the first account is marked`() = runTest {
    val fixture = fixture(RetainedState(listOf(MARKED_A, RECORD_B), DATASET_A.subject))

    assertIs<DataOutcome.Success<*>>(fixture.controller.open(DATASET_B, DatasetAccess.Linked))
    assertEquals(DATASET_B, fixture.openDataset())
    assertIs<DataOutcome.Success<*>>(
        fixture.controller.ensureOpen(Dataset.Guest, DatasetAccess.Linked)
    )
    assertEquals(Dataset.Guest, fixture.openDataset())
  }

  @Test
  fun `a refused open leaves the open session as it was`() = runTest {
    val fixture = fixture(RetainedState(listOf(MARKED_A), DATASET_A.subject))
    fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
    val before = (fixture.controller.active.value as ActiveDataset.Open).session

    assertErasePending(fixture.controller.open(DATASET_A, DatasetAccess.Linked))

    assertEquals(before, (fixture.controller.active.value as ActiveDataset.Open).session)
  }

  @Test
  fun `an unreadable store refuses every Google dataset and never the guest`() = runTest {
    val fixture = fixture(RetainedState.Empty)
    fixture.retained.failReads(DataError.Local(IllegalStateException()))

    listOf(DATASET_A, DATASET_B).forEach {
      val failure = assertIs<DataOutcome.Failure>(fixture.controller.open(it, DatasetAccess.Linked))
      assertIs<DataError.RetainedStoreUnreadable>(failure.error)
    }
    assertIs<DataOutcome.Success<*>>(fixture.controller.open(Dataset.Guest, DatasetAccess.Linked))
  }

  @Test
  fun `a gated account without a marker is refused and opens again once released`() = runTest {
    val fixture = fixture(RetainedState(listOf(RetainedRecord(DATASET_A, GuestClaim.None)), null))
    fixture.gate.hold(DATASET_A.subject)

    assertErasePending(fixture.controller.open(DATASET_A, DatasetAccess.Linked))
    assertIs<DataOutcome.Success<*>>(fixture.controller.open(DATASET_B, DatasetAccess.Linked))

    fixture.gate.release(DATASET_A.subject)

    assertIs<DataOutcome.Success<*>>(fixture.controller.open(DATASET_A, DatasetAccess.Linked))
    assertEquals(DATASET_A, fixture.openDataset())
  }

  @Test
  fun `a held gate refuses even the dataset that is already open`() = runTest {
    val fixture = fixture(RetainedState(listOf(RetainedRecord(DATASET_A, GuestClaim.None)), null))
    fixture.controller.open(DATASET_A, DatasetAccess.Linked)
    fixture.gate.hold(DATASET_A.subject)

    assertErasePending(fixture.controller.ensureOpen(DATASET_A, DatasetAccess.Linked))
  }

  // ---- selection through the transitions ---------------------------------------------------

  @Test
  fun `a marked linked account starts on the guest with no offer and its dataset never opens`() =
      runTest {
        val fixture = fixture(RetainedState(listOf(MARKED_A), DATASET_A.subject))
        fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        val transitions = fixture.transitions(backgroundScope)

        transitions.start()
        runCurrent()

        assertEquals(
            TransitionState.Idle(StartupSelection.ErasePending(DATASET_A)),
            transitions.state.value,
        )
        assertEquals(Dataset.Guest, fixture.openDataset())
        assertTrue(DATASET_A !in fixture.bootstrapped)
      }

  @Test
  fun `linked as another account with only the first marked opens that account normally`() =
      runTest {
        val fixture = fixture(RetainedState(listOf(MARKED_A, RECORD_B), DATASET_A.subject))
        fixture.links.state.value = DataOutcome.Success(LINK_B)
        val transitions = fixture.transitions(backgroundScope)

        transitions.start()
        runCurrent()

        assertEquals(DATASET_B, fixture.openDataset())
        assertEquals(
            TransitionState.Idle(
                StartupSelection.OpenGoogle(DATASET_B, DatasetAccess.Linked, false)
            ),
            transitions.state.value,
        )
      }

  @Test
  fun `an owed sign-out of the linked account starts on the guest and creates nothing`() = runTest {
    val fixture = fixture(RetainedState.Empty)
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    fixture.retained.signOutOwed = DATASET_A.subject
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        transitions.state.value,
    )
    assertEquals(Dataset.Guest, fixture.openDataset())
    assertTrue(fixture.factory.googleDatasetIds().isEmpty())
  }

  @Test
  fun `a pending sign-out that cannot be read starts on the guest with the error`() = runTest {
    val fixture = fixture(RetainedState(listOf(RetainedRecord(DATASET_A, GuestClaim.None)), null))
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    fixture.retained.failSignOutPendingReads(DataError.Local(IllegalStateException()))
    val transitions = fixture.transitions(backgroundScope)

    transitions.start()
    runCurrent()

    val idle = assertIs<TransitionState.Idle>(transitions.state.value)
    assertIs<StartupSelection.GuestWithError>(idle.selection)
    assertEquals(Dataset.Guest, fixture.openDataset())
  }

  @Test
  fun `a successful sign-out clears a stale owed sign-out`() = runTest {
    val fixture = fixture(RetainedState(listOf(RetainedRecord(DATASET_A, GuestClaim.None)), null))
    fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    val transitions = fixture.transitions(backgroundScope)
    transitions.start()
    runCurrent()
    fixture.retained.signOutOwed = DATASET_A.subject

    transitions.signOut()
    runCurrent()

    assertNull(fixture.retained.signOutOwed)
    assertEquals(1, fixture.links.signOutCalls)
  }

  @Test
  fun `linking another account makes an owed sign-out stale and never signs that account out`() =
      runTest {
        val fixture = fixture(RetainedState(listOf(RECORD_B), null))
        fixture.links.state.value = DataOutcome.Success(LINK_B)
        fixture.retained.signOutOwed = DATASET_A.subject
        val transitions = fixture.transitions(backgroundScope)

        transitions.start()
        runCurrent()

        assertNull(fixture.retained.signOutOwed)
        assertEquals(0, fixture.links.signOutCalls)
        assertEquals(DATASET_B, fixture.openDataset())
      }

  // ---- recovery finishes the owed sign-out -------------------------------------------------

  @Test
  fun `recovery signs out the erased account once and clears the flag`() = runTest {
    val recovery = recovery()
    recovery.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    recovery.fixture.retained.signOutOwed = DATASET_A.subject

    recovery.run()

    assertEquals(1, recovery.fixture.links.signOutCalls)
    assertNull(recovery.fixture.retained.signOutOwed)
    assertEquals(DataOutcome.Success(AccountLink.Guest), recovery.fixture.links.state.value)
  }

  @Test
  fun `recovery only clears the flag when the person already signed out`() = runTest {
    val recovery = recovery()
    recovery.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    recovery.fixture.retained.signOutOwed = DATASET_A.subject

    recovery.run()

    assertEquals(0, recovery.fixture.links.signOutCalls)
    assertNull(recovery.fixture.retained.signOutOwed)
  }

  @Test
  fun `recovery never signs another account out of its own session`() = runTest {
    val recovery = recovery()
    recovery.fixture.links.state.value = DataOutcome.Success(LINK_B)
    recovery.fixture.retained.signOutOwed = DATASET_A.subject

    recovery.run()

    assertEquals(0, recovery.fixture.links.signOutCalls)
    assertNull(recovery.fixture.retained.signOutOwed)
    assertEquals(DataOutcome.Success(LINK_B), recovery.fixture.links.state.value)
  }

  @Test
  fun `recovery leaves an undecided link alone and clears the flag`() = runTest {
    val recovery = recovery()
    recovery.fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
    recovery.fixture.retained.signOutOwed = DATASET_A.subject

    recovery.run()

    assertEquals(0, recovery.fixture.links.signOutCalls)
    assertNull(recovery.fixture.retained.signOutOwed)
  }

  @Test
  fun `a failing sign-out keeps the flag and the next start retries it`() = runTest {
    val recovery = recovery()
    recovery.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    recovery.fixture.retained.signOutOwed = DATASET_A.subject
    recovery.fixture.links.signOutResult = {
      DataOutcome.Failure(DataError.Local(IllegalStateException()))
    }

    recovery.run()

    assertEquals(DATASET_A.subject, recovery.fixture.retained.signOutOwed)
    assertEquals(1, recovery.fixture.links.signOutCalls)

    recovery.fixture.links.signOutResult = { DataOutcome.Success(Unit) }
    recovery.run()

    assertNull(recovery.fixture.retained.signOutOwed)
    assertEquals(2, recovery.fixture.links.signOutCalls)
  }

  @Test
  fun `a sign-out that throws is reported, keeps the flag and never escapes recovery`() = runTest {
    val recovery = recovery()
    recovery.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    recovery.fixture.retained.signOutOwed = DATASET_A.subject
    recovery.fixture.links.signOutResult = { error("the platform client failed") }

    recovery.run()

    assertEquals(DATASET_A.subject, recovery.fixture.retained.signOutOwed)
    assertEquals(listOf(DataOperation.ACCOUNT_LINK_SET_GUEST), recovery.failures.failures)
  }

  @Test
  fun `a flag or a link that cannot be read keeps everything for the next start`() = runTest {
    val unreadableFlag = recovery()
    unreadableFlag.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
    unreadableFlag.fixture.retained.failSignOutPendingReads(
        DataError.Local(IllegalStateException())
    )

    unreadableFlag.run()

    assertEquals(0, unreadableFlag.fixture.links.signOutCalls)

    val unreadableLink = recovery()
    unreadableLink.fixture.retained.signOutOwed = DATASET_A.subject
    unreadableLink.fixture.links.state.value =
        DataOutcome.Failure(DataError.Local(IllegalStateException()))

    unreadableLink.run()

    assertEquals(0, unreadableLink.fixture.links.signOutCalls)
    assertEquals(DATASET_A.subject, unreadableLink.fixture.retained.signOutOwed)
  }

  @Test
  fun `a crash after the record was cleared restarts signed out on the guest with no offer`() =
      runTest {
        val fixture = fixture(RetainedState.Empty)
        fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        fixture.retained.signOutOwed = DATASET_A.subject
        val recovery = recoveryOver(fixture)
        val transitions = fixture.transitions(backgroundScope, recovery.recovery)

        transitions.start()
        runCurrent()

        assertEquals(DataOutcome.Success(AccountLink.Guest), fixture.links.state.value)
        assertNull(fixture.retained.signOutOwed)
        assertEquals(Dataset.Guest, fixture.openDataset())
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
            transitions.state.value,
        )
        assertTrue(fixture.factory.googleDatasetIds().isEmpty())
      }

  // ---- the association guards --------------------------------------------------------------

  @Test
  fun `every association operation refuses a marked account before changing anything`() = runTest {
    val bed = JoinTestBed(this, directory, MARKED_A)
    beds += bed
    bed.guest(GUEST_USER_ROWS)
    val guestBefore = bed.harness.guestRows()
    val files = bed.googleFiles()

    assertNull(bed.association.createFromSeeds().await())
    assertNull(bed.association.move().await())
    assertNull(bed.association.join(DRIVE_DATASET.id).await())
    assertNull(bed.association.mergeGuestInto(DATASET_A).await())

    assertEquals(MARKED_A, bed.record)
    assertEquals(guestBefore, bed.harness.guestRows())
    assertEquals(files, bed.googleFiles())
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertTrue(bed.reachedSteps.isEmpty())
    assertEquals(emptyList(), bed.remote.createdKinds())
  }

  @Test
  fun `the typed refusal comes from the guard of each association operation`() = runTest {
    val bed = JoinTestBed(this, directory, MARKED_A)
    beds += bed

    assertFailsWith<DataError.ErasePendingException> {
      bed.fixture.retained.requireNotErasing(DATASET_A.subject)
    }
    bed.fixture.retained.requireNotErasing(DATASET_B.subject)
  }

  // ---- support -----------------------------------------------------------------------------

  private fun assertErasePending(outcome: DataOutcome<*>) {
    assertIs<DataError.ErasePendingException>(assertIs<DataOutcome.Failure>(outcome).error)
  }

  private fun TestScope.fixture(state: RetainedState): TransitionsFixture =
      TransitionsFixture(this, directory).also {
        it.retained.set(state)
        fixtures += it
      }

  private class RecoveryWorld(
      val fixture: TransitionsFixture,
      val recovery: DatasetRecovery,
      val failures: RecordingFailureReporter,
  ) {
    suspend fun run() = recovery.recover(PendingScope)
  }

  private fun TestScope.recovery(): RecoveryWorld = recoveryOver(fixture(RetainedState.Empty))

  private fun TestScope.recoveryOver(fixture: TransitionsFixture): RecoveryWorld {
    val failures = RecordingFailureReporter()
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    val storage = AssociationStorage(fixture.controller, fixture.factory, PendingNode, dispatcher)
    val eraser = GuestEraser(fixture.retained, fixture.controller, storage, failures)
    val recovery =
        DatasetRecovery(
            fixture.retained,
            storage,
            eraser,
            NoOrphanLedger,
            RecordingOrphanReporter(),
            fixture.links,
            failures,
        )
    return RecoveryWorld(fixture, recovery, failures)
  }
}
