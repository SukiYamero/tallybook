package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.data.sync.ownStamp
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private object RestartNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")
private val DATASET_A = TEST_GOOGLE_DATASET
private val DATASET_B = Dataset.Google(DatasetId.parse("dataset-b-0001")!!, ACCOUNT_B.subject)
private val RECORD_B = RetainedRecord(DATASET_B, GuestClaim.None)
private val ROW_A = movimientoAggregate("mov-a", ownStamp(1))
private val ROW_B = movimientoAggregate("mov-b", ownStamp(2))
private val ROW_GUEST = movimientoAggregate("mov-guest", ownStamp(3))

/** What persists across a restart: the retained store, the link and the owed sign-out. */
private class Persisted(
    val state: RetainedState,
    val link: AccountLink,
    val signOutOwed: String?,
)

/** One app process over [bed]'s folder, started the way the Activity starts it. */
@OptIn(ExperimentalCoroutinesApi::class)
private class Process(test: TestScope, val bed: LocalDataBed, persisted: Persisted) {
  val fixture = TransitionsFixture(test, bed.directory, requireGoogleFile = true)
  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
  private val storage =
      AssociationStorage(fixture.controller, fixture.factory, RestartNode, dispatcher)
  val eraser =
      RetainedDatasetEraser(
          fixture.controller,
          fixture.retained,
          storage,
          FakeLocalArtifacts(),
          bed.protectedCopies,
          ErasureGate(),
      )
  val transitions: DatasetTransitions
  val startup = AppStartupViewModel(fixture.controller, fixture.links, test.backgroundScope)

  init {
    fixture.retained.set(persisted.state)
    fixture.retained.signOutOwed = persisted.signOutOwed
    fixture.links.state.value = DataOutcome.Success(persisted.link)
    val recovery =
        DatasetRecovery(
            fixture.retained,
            storage,
            GuestEraser(fixture.retained, fixture.controller, storage, DataFailureReporter.None),
            NoOrphanLedger,
            RecordingOrphanReporter(),
            fixture.links,
            DataFailureReporter.None,
        )
    transitions = fixture.transitions(test.backgroundScope, recovery)
  }

  fun persisted() =
      Persisted(
          fixture.retained.current,
          (fixture.links.state.value as DataOutcome.Success).data,
          fixture.retained.signOutOwed,
      )

  val selection: StartupSelection?
    get() = (transitions.state.value as? TransitionState.Idle)?.selection

  fun close() = fixture.close()
}

/**
 * A restart after the person left an account: the welcome screen, no Google call, no association
 * offer, and every other account's record and files untouched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SignOutRestartTest {
  private lateinit var directory: File
  private lateinit var bed: LocalDataBed
  private val processes = mutableListOf<Process>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("sign-out-restart").toFile()
    bed = LocalDataBed(directory)
  }

  @AfterTest
  fun tearDown() {
    processes.forEach(Process::close)
    directory.deleteRecursively()
  }

  @Test
  fun `a restart after a normal sign-out lands on the welcome screen`() = runTest {
    seed(DATASET_A, ROW_A)
    seed(DATASET_B, ROW_B)
    val running = process(Persisted(RetainedState(listOf(recordA(), RECORD_B)), LINK_A, null))
    running.transitions.start()
    runCurrent()
    assertEquals(DATASET_A, running.fixture.openDataset())
    val otherBefore = other()

    running.transitions.signOut()
    runCurrent()
    assertEquals(AppStartupUiState.Onboarding, running.startup.uiState.value)

    val restarted = process(running.persisted())
    restarted.transitions.start()
    runCurrent()

    assertWelcome(restarted)
    assertEquals(otherBefore, other())
    assertEquals(listOf(recordA(), RECORD_B), restarted.fixture.retained.current.records)
    assertEquals(listOf(ROW_A), rowsOf(DATASET_A))
    assertTrue(restarted.fixture.factory.driversOf(DATASET_A).isEmpty())
    assertEquals(0, restarted.fixture.links.signOutCalls)
  }

  @Test
  fun `a restart after a completed Google erasure lands on the welcome screen`() = runTest {
    seed(DATASET_A, ROW_A)
    seed(DATASET_B, ROW_B)
    seed(Dataset.Guest, ROW_GUEST)
    val claimed = RetainedRecord(DATASET_A, GuestClaim.Moved)
    val running = process(Persisted(RetainedState(listOf(claimed, RECORD_B)), LINK_A, null))
    running.transitions.start()
    runCurrent()
    val otherBefore = other()

    // The end of the account erasure: the local half under the completed authority, then the
    // sign-out its clear owes.
    running.eraser.eraseLocal(
        DATASET_A.subject,
        LocalEraseScope.AllGoogleData,
        ClearAuthority.ErasureCompleted,
        alsoGuestCopy = true,
    )
    assertEquals(DATASET_A.subject, running.fixture.retained.signOutOwed)
    running.transitions.signOut()
    runCurrent()
    assertNull(running.fixture.retained.signOutOwed)
    assertEquals(Dataset.Guest, running.fixture.openDataset())
    assertEquals(emptyList(), rowsOf(Dataset.Guest))

    val restarted = process(running.persisted())
    restarted.transitions.start()
    runCurrent()

    assertWelcome(restarted)
    assertEquals(Dataset.Guest, restarted.fixture.openDataset())
    assertEquals(emptyList(), rowsOf(Dataset.Guest))
    assertEquals(otherBefore, other())
    assertEquals(listOf(RECORD_B), restarted.fixture.retained.current.records)
    assertEquals(0, restarted.fixture.links.signOutCalls)
  }

  @Test
  fun `a restart in the sign-out-pending crash window lands on the welcome screen`() = runTest {
    seed(DATASET_B, ROW_B)
    seed(Dataset.Guest, ROW_GUEST)
    val otherBefore = other()
    // The erasure cleared A's record and recorded the owed sign-out in one write, then the process
    // died with the link still A's.
    val crashed =
        Persisted(RetainedState(listOf(RECORD_B)), LINK_A, signOutOwed = DATASET_A.subject)

    val restarted = process(crashed)
    restarted.transitions.start()
    runCurrent()

    assertWelcome(restarted)
    assertNull(restarted.fixture.retained.signOutOwed)
    assertEquals(Dataset.Guest, restarted.fixture.openDataset())
    assertEquals(listOf(ROW_GUEST), rowsOf(Dataset.Guest))
    assertEquals(otherBefore, other())
    assertEquals(listOf(RECORD_B), restarted.fixture.retained.current.records)
    // Finishing the owed sign-out is the one call, and it never asks Google for anything else.
    assertEquals(1, restarted.fixture.links.signOutCalls)
  }

  private fun assertWelcome(restarted: Process) {
    assertEquals(DataOutcome.Success(AccountLink.Undecided), restarted.fixture.links.state.value)
    assertEquals(AppStartupUiState.Onboarding, restarted.startup.uiState.value)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        restarted.transitions.state.value,
    )
    assertEquals(0, restarted.fixture.links.signInCalls)
    assertTrue(restarted.fixture.links.connectedAccounts.isEmpty())
    assertEquals(0, restarted.fixture.links.guestCalls)
    assertTrue(restarted.fixture.factory.driversOf(DATASET_B).isEmpty())
  }

  private fun recordA() = RetainedRecord(DATASET_A, GuestClaim.None)

  private fun TestScope.process(persisted: Persisted): Process =
      Process(this, bed, persisted).also(processes::add)

  private fun other() = bed.snapshot(ACCOUNT_B.subject, listOf(DATASET_B))

  private fun seed(dataset: Dataset, row: SyncAggregate) {
    if (dataset is Dataset.Google) bed.writeDatabase(dataset)
    withFile(dataset) { it.upsertAggregateRaw(row) }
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

  private companion object {
    val LINK_A = TEST_GOOGLE_LINK
  }
}
