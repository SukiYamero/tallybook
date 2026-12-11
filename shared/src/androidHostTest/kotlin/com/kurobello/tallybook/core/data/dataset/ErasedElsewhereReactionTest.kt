package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_B
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_FORMER
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ORPHAN
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_FORMER
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_ORPHAN
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.GUEST_ROW
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasedElsewhereNoticeViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.NoticeUiState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private object ReactionNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

private class Reports : DataFailureReporter {
  val failures = mutableListOf<Pair<DataOperation, Throwable>>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += operation to cause
  }
}

private val STEPS: List<SyncCheckpoint> =
    listOf(
            ErasureSteps.SessionClosed,
            ErasureSteps.LocalFiles,
            ErasureSteps.RecordCleared,
            ErasureSteps.SignedOut,
        )
        .map(ErasureSteps::checkpoint)
private val A_NEW = Dataset.Google(DatasetId.parse("0a1b2c3d-0010")!!, A_DATASET.subject)

/** The reaction over real files: A (and optionally B and the guest) on one phone. */
@OptIn(ExperimentalCoroutinesApi::class)
private class ReactionBed(
    private val test: TestScope,
    val directory: File,
    state: RetainedState,
    link: AccountLink = TEST_GOOGLE_LINK,
) {
  val fixture = TransitionsFixture(test, directory, requireGoogleFile = true)
  val files = LocalDataBed(directory)
  val artifacts = FakeLocalArtifacts()
  val reports = Reports()
  val reached = mutableListOf<SyncCheckpoint>()
  var atCheckpoint: suspend (SyncCheckpoint) -> Unit = {}
  val retained = fixture.retained

  private val checkpoints = SyncCheckpoints {
    reached += it
    atCheckpoint(it)
  }
  val faults = FaultyDeletes(fixture.factory)
  private val storage =
      AssociationStorage(
          fixture.controller,
          faults,
          ReactionNode,
          StandardTestDispatcher(test.testScheduler),
      )
  private val eraser =
      RetainedDatasetEraser(
          fixture.controller,
          retained,
          storage,
          artifacts,
          files.protectedCopies,
          fixture.gate,
      )
  private val owed = OwedSignOut(retained, fixture.links)
  val finisher =
      ErasedElsewhereFinisher(
          retained,
          fixture.links,
          fixture.controller,
          { eraser },
          owed,
          fixture.gate,
          reports,
          checkpoints,
      )
  private val recovery =
      DatasetRecovery(
          retained,
          storage,
          GuestEraser(retained, fixture.controller, storage, DataFailureReporter.None),
          NoOrphanLedger,
          RecordingOrphanReporter(),
          fixture.links,
          DataFailureReporter.None,
          owed,
          finisher,
          guestCopyEraser = { eraser },
      )
  val transitions = fixture.transitions(test.backgroundScope, recovery, finisher)
  val reaction =
      ErasedElsewhereReaction(retained, fixture.gate, finisher, transitions, test.backgroundScope)

  val states = mutableListOf<TransitionState>()
  val failureSignals = mutableListOf<Unit>()

  init {
    retained.set(state)
    fixture.links.state.value = DataOutcome.Success(link)
    transitions.state.onEach { states += it }.launchIn(test.backgroundScope)
    reaction.failures.onEach { failureSignals += it }.launchIn(test.backgroundScope)
  }

  val selection: StartupSelection?
    get() = (transitions.state.value as? TransitionState.Idle)?.selection

  fun start(): ReactionBed {
    transitions.start()
    test.runCurrent()
    check(selection != null) { "startup did not settle: $states" }
    return this
  }

  fun settle() = test.runCurrent()

  fun request(
      owner: Dataset.Google = A_DATASET,
      ids: Set<DatasetId> = setOf(owner.id),
      device: String? = "Pixel 8",
  ) {
    reaction.requested(owner, ids, device)
    test.runCurrent()
  }

  val link: AccountLink
    get() = (fixture.links.state.value as DataOutcome.Success).data

  fun intentOf(dataset: Dataset.Google): ErasedElsewhereIntent? =
      retained.current.recordOf(dataset.subject)?.erasedElsewhere

  fun seed(dataset: Dataset, row: SyncAggregate) {
    if (dataset is Dataset.Google && !files.exists(dataset)) files.writeDatabase(dataset)
    withFile(dataset) { it.upsertAggregateRaw(row) }
  }

  /** The rows of [dataset] on disk; `null` when its file is gone. */
  fun rowsOf(dataset: Dataset): List<SyncAggregate>? =
      if (files.exists(dataset)) withFile(dataset) { it.selectAllAggregates() } else null

  private fun <T> withFile(dataset: Dataset, block: (TallybookDatabase) -> T): T {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      return block(TallybookDatabase(driver))
    } finally {
      driver.close()
    }
  }

  fun close() = fixture.close()
}

@OptIn(ExperimentalCoroutinesApi::class)
class ErasedElsewhereReactionTest {
  private lateinit var directory: File
  private val beds = mutableListOf<ReactionBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("erased-elsewhere").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach(ReactionBed::close)
    directory.deleteRecursively()
  }

  private fun TestScope.bed(
      state: RetainedState,
      link: AccountLink = TEST_GOOGLE_LINK,
  ): ReactionBed = ReactionBed(this, directory, state, link).also { beds += it }

  // ---- the happy path -----------------------------------------------------------------------

  @Test
  fun `the reaction erases the account and leaves B and the guest untouched`() = runTest {
    val bed = bed(retainedOf(recordA(former = A_FORMER), recordB()))
    listOf(A_DATASET, A_FORMER, B_DATASET, B_FORMER).forEach { bed.files.writeDatabase(it) }
    bed.files.writeDatabase(A_ORPHAN)
    bed.files.writeDatabase(B_ORPHAN)
    bed.seed(A_DATASET, A_ROW)
    bed.seed(B_DATASET, B_ROW)
    bed.seed(Dataset.Guest, GUEST_ROW)
    bed.files.saveCopy(A_DATASET)
    bed.files.saveCopy(B_DATASET)
    bed.start()
    assertEquals(A_DATASET, bed.fixture.openDataset())
    val bFiles = bed.files.snapshot(ACCOUNT_B.subject, listOf(B_DATASET, B_FORMER, B_ORPHAN))
    val bRecord = bed.retained.current.recordOf(ACCOUNT_B.subject)
    val guestRows = checkNotNull(bed.rowsOf(Dataset.Guest))

    bed.request()

    listOf(A_DATASET, A_FORMER, A_ORPHAN).forEach { assertFalse(bed.files.exists(it), "$it") }
    assertTrue(bed.files.copiesOf(A_DATASET.subject).isEmpty())
    assertEquals(
        listOf<ExportOwner>(ExportOwner.Account(A_DATASET.subject)),
        bed.artifacts.clearedOwners,
    )
    assertNull(bed.retained.current.recordOf(A_DATASET.subject))
    assertEquals(bRecord, bed.retained.current.recordOf(ACCOUNT_B.subject))
    assertEquals(
        bFiles,
        bed.files.snapshot(ACCOUNT_B.subject, listOf(B_DATASET, B_FORMER, B_ORPHAN)),
    )
    assertEquals(guestRows, bed.rowsOf(Dataset.Guest))
    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
    assertNull(bed.retained.signOutOwed)
    assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(false)),
        bed.transitions.state.value,
    )
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertFalse(bed.fixture.gate.isHeld(A_DATASET.subject))
    assertEquals(STEPS, bed.reached)
    assertTrue(bed.failureSignals.isEmpty())
  }

  @Test
  fun `the reaction lands on the welcome screen with the notice until it is acknowledged`() =
      runTest {
        val bed = bed(retainedOf(recordA()))
        bed.files.writeDatabase(A_DATASET)
        bed.start()
        val startup =
            AppStartupViewModel(
                bed.fixture.controller,
                bed.fixture.links,
                backgroundScope,
                signOutPending = bed.retained.signOutPending,
            )
        val notice = ErasedElsewhereNoticeViewModel(bed.retained, backgroundScope)
        backgroundScope.launch { notice.uiState.collect {} }
        runCurrent()
        assertNull(notice.uiState.value)

        bed.request(device = "Pixel 8")
        runCurrent()

        assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
        assertEquals(NoticeUiState("Pixel 8"), notice.uiState.value)

        notice.onUnderstood()
        runCurrent()

        assertNull(notice.uiState.value)
        assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
      }

  @Test
  fun `a moved guest copy goes with the account and the guest opens fresh`() = runTest {
    val bed = bed(retainedOf(recordA(claim = GuestClaim.Moved)))
    bed.files.writeDatabase(A_DATASET)
    bed.seed(Dataset.Guest, GUEST_ROW)
    bed.start()
    val before = bed.fixture.controller.active.value

    bed.request()

    assertNotEquals(before, bed.fixture.controller.active.value)
    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
    assertNull(bed.retained.current.claimed)
    assertNull(bed.retained.current.recordOf(A_DATASET.subject))
  }

  @Test
  fun `an unreadable moved guest copy is deleted too`() = runTest {
    val bed = bed(retainedOf(recordA(claim = GuestClaim.Moved)))
    bed.files.writeDatabase(A_DATASET)
    bed.files.databaseFile(Dataset.Guest).writeText("this is not a database")
    bed.start()

    bed.request()

    assertEquals(Dataset.Guest, bed.fixture.openDataset())
    assertEquals(emptyList(), bed.rowsOf(Dataset.Guest))
    assertNull(bed.retained.current.recordOf(A_DATASET.subject))
    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
  }

  @Test
  fun `a claim held by B leaves the guest untouched`() = runTest {
    val bed = bed(retainedOf(recordA(), recordB()))
    bed.files.writeDatabase(A_DATASET)
    bed.seed(Dataset.Guest, GUEST_ROW)
    val guestRows = bed.rowsOf(Dataset.Guest)
    bed.start()
    assertIs<DataOutcome.Success<*>>(bed.retained.markGuestPendingErase(ACCOUNT_B.subject))

    bed.request()

    assertEquals(guestRows, bed.rowsOf(Dataset.Guest))
    assertEquals(GuestClaim.Moved, bed.retained.current.recordOf(ACCOUNT_B.subject)?.guestClaim)
    assertNull(bed.retained.current.recordOf(A_DATASET.subject))
  }

  // ---- guards -------------------------------------------------------------------------------

  @Test
  fun `a request after the record moved to a new dataset erases nothing and shows no notice`() =
      runTest {
        val bed = bed(retainedOf(RetainedRecord(A_NEW, GuestClaim.None)))
        bed.files.writeDatabase(A_NEW)
        bed.files.writeDatabase(A_DATASET)
        bed.start()
        val epoch = (bed.fixture.controller.active.value as ActiveDataset.Open).session.epoch
        val before = bed.states.size

        bed.request(owner = A_DATASET)

        assertNull(bed.intentOf(A_NEW))
        assertTrue(bed.files.exists(A_NEW))
        assertTrue(bed.files.exists(A_DATASET))
        assertNull(bed.retained.pendingNotice)
        assertEquals(A_NEW, bed.fixture.openDataset())
        assertEquals(
            epoch,
            (bed.fixture.controller.active.value as ActiveDataset.Open).session.epoch,
        )
        assertFalse(
            bed.fixture.gate.isHeld(A_NEW.subject),
            "the gate outlived a request that applied to nothing",
        )
        assertTrue(bed.states.drop(before).none { it is TransitionState.Working })
      }

  @Test
  fun `a record that carries the erase marker ignores a request`() = runTest {
    val bed = bed(retainedOf(recordA(marked = TEST_ERASE_PLAN)))
    bed.files.writeDatabase(A_DATASET)
    bed.start()
    assertEquals(
        TransitionState.Idle(StartupSelection.ErasePending(A_DATASET)),
        bed.transitions.state.value,
    )

    bed.request()

    assertNull(bed.intentOf(A_DATASET))
    assertTrue(bed.files.exists(A_DATASET))
    assertFalse(bed.fixture.gate.isHeld(A_DATASET.subject))
    assertNull(bed.retained.pendingNotice)
  }

  @Test
  fun `a request for a record that is gone has no effect`() = runTest {
    val bed = bed(RetainedState.Empty, AccountLink.Guest)
    bed.start()

    bed.request()

    assertEquals(RetainedState.Empty, bed.retained.current)
    assertFalse(bed.fixture.gate.isHeld(A_DATASET.subject))
    assertNull(bed.retained.pendingNotice)
  }

  @Test
  fun `an intent of A waits while B is linked and finishes when A is selected without touching B`() =
      runTest {
        val bed = bed(retainedOf(recordA(), recordB(former = null)), AccountLink.Google(ACCOUNT_B))
        bed.files.writeDatabase(A_DATASET)
        bed.files.writeDatabase(B_DATASET)
        bed.start()
        bed.retained.markErasedElsewhere(A_DATASET.subject, setOf(A_DATASET.id), "Pixel 8")
        bed.settle()
        val bRecord = bed.retained.current.recordOf(ACCOUNT_B.subject)
        val bFiles = bed.files.snapshot(ACCOUNT_B.subject, listOf(B_DATASET))

        assertEquals(B_DATASET, bed.fixture.openDataset())
        assertTrue(bed.files.exists(A_DATASET))
        assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))
        assertEquals(emptyList(), bed.reached)

        bed.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        bed.settle()

        assertFalse(bed.files.exists(A_DATASET))
        assertNull(bed.retained.current.recordOf(A_DATASET.subject))
        assertEquals(bRecord, bed.retained.current.recordOf(ACCOUNT_B.subject))
        assertEquals(bFiles, bed.files.snapshot(ACCOUNT_B.subject, listOf(B_DATASET)))
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
      }

  @Test
  fun `an account that is not linked reacts after it signs in and the first cycle asks`() =
      runTest {
        val bed = bed(retainedOf(recordA(), recordB(former = null)), AccountLink.Google(ACCOUNT_B))
        bed.files.writeDatabase(A_DATASET)
        bed.files.writeDatabase(B_DATASET)
        bed.start()
        assertEquals(B_DATASET, bed.fixture.openDataset())
        bed.fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
        bed.settle()
        assertEquals(A_DATASET, bed.fixture.openDataset())

        bed.request()

        assertFalse(bed.files.exists(A_DATASET))
        assertTrue(bed.files.exists(B_DATASET))
        assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
      }

  @Test
  fun `the guest check never erases the claim of a record that carries the intent`() = runTest {
    val locked =
        recordA(claim = GuestClaim.Moved).copy(erasedElsewhere = ErasedElsewhereIntent(null))
    val bed = bed(retainedOf(locked), AccountLink.Guest)
    bed.files.writeDatabase(A_DATASET)
    bed.seed(Dataset.Guest, GUEST_ROW)
    val storage =
        AssociationStorage(
            bed.fixture.controller,
            bed.fixture.factory,
            ReactionNode,
            StandardTestDispatcher(testScheduler),
        )
    val eraser =
        GuestEraser(bed.retained, bed.fixture.controller, storage, DataFailureReporter.None)

    assertFalse(eraser.hasPendingErase())
  }

  // ---- a moved guest copy never opens as a usable guest -------------------------------------

  private fun TestScope.movedBed(
      intent: Boolean = false,
      link: AccountLink = TEST_GOOGLE_LINK,
  ): ReactionBed {
    val record =
        recordA(claim = GuestClaim.Moved).let {
          if (intent) it.copy(erasedElsewhere = ErasedElsewhereIntent("Pixel 8")) else it
        }
    val bed = bed(retainedOf(record), link)
    bed.files.writeDatabase(A_DATASET)
    bed.seed(A_DATASET, A_ROW)
    bed.seed(Dataset.Guest, GUEST_ROW)
    return bed
  }

  private fun ReactionBed.assertClaimFreeEmptyGuest(what: String) {
    assertEquals(Dataset.Guest, fixture.openDataset(), what)
    assertNull(retained.current.claimed, what)
    assertEquals(emptyList(), rowsOf(Dataset.Guest), "$what: the guest holds the account's rows")
  }

  private fun ReactionBed.assertNoInteractiveGuest(what: String) {
    assertNull(fixture.openDataset(), "$what: a dataset is open")
    assertEquals(GuestClaim.Moved, retained.current.recordOf(A_DATASET.subject)?.guestClaim, what)
  }

  private fun TestScope.failureAfterTheClaimWasReleased(step: Int) {
    val bed = movedBed().start()
    bed.atCheckpoint = { if (it == ErasureSteps.checkpoint(step)) throw IOException("disk") }

    bed.request()

    bed.assertClaimFreeEmptyGuest("step $step")
    assertTrue(bed.failureSignals.isNotEmpty(), "step $step")
    assertTrue(bed.states.none { it is TransitionState.Failed }, "step $step")

    bed.atCheckpoint = {}
    bed.reaction.retry()
    bed.settle()

    assertNull(bed.retained.current.recordOf(A_DATASET.subject), "step $step")
    assertNull(bed.retained.current.claimed, "step $step")
    assertFalse(bed.files.exists(A_DATASET), "step $step")
    assertEquals(Dataset.Guest, bed.fixture.openDataset(), "step $step")
  }

  @Test
  fun `a failure once the session closed opens a claim-free guest`() = runTest {
    failureAfterTheClaimWasReleased(ErasureSteps.SessionClosed)
  }

  @Test
  fun `a failure after the files went opens a claim-free guest`() = runTest {
    failureAfterTheClaimWasReleased(ErasureSteps.LocalFiles)
  }

  @Test
  fun `a failure after the record was cleared opens a claim-free guest`() = runTest {
    failureAfterTheClaimWasReleased(ErasureSteps.RecordCleared)
  }

  @Test
  fun `a failing delete of the account's files opens a claim-free guest`() = runTest {
    val bed = movedBed().start()
    bed.faults.failing = { it == A_DATASET }

    bed.request()

    bed.assertClaimFreeEmptyGuest("the account's file could not be deleted")
    assertTrue(bed.files.exists(A_DATASET))
    assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))
  }

  @Test
  fun `a guest copy that cannot be deleted leaves no guest open and the retry finishes`() =
      runTest {
        val bed = movedBed().start()
        bed.faults.failing = { it == Dataset.Guest }

        bed.request()

        bed.assertNoInteractiveGuest("the guest copy could not be deleted")
        assertTrue(bed.files.exists(A_DATASET))
        assertEquals(1, bed.failureSignals.size)

        bed.faults.failing = { false }
        bed.reaction.retry()
        bed.settle()

        bed.assertClaimFreeEmptyGuest("the retry")
        assertNull(bed.retained.current.recordOf(A_DATASET.subject))
      }

  @Test
  fun `a claim that cannot be released leaves no guest open and the retry finishes`() = runTest {
    val bed = movedBed().start()
    bed.retained.failClaimRelease = true

    bed.request()

    bed.assertNoInteractiveGuest("the claim could not be released")
    assertEquals(1, bed.failureSignals.size)

    bed.retained.failClaimRelease = false
    bed.reaction.retry()
    bed.settle()

    bed.assertClaimFreeEmptyGuest("the retry")
    assertNull(bed.retained.current.recordOf(A_DATASET.subject))
  }

  @Test
  fun `a start that fails after the claim was released opens a claim-free guest`() = runTest {
    val bed = movedBed(intent = true)
    bed.atCheckpoint = {
      if (it == ErasureSteps.checkpoint(ErasureSteps.LocalFiles)) throw IOException("disk")
    }

    bed.start()

    bed.assertClaimFreeEmptyGuest("startup")
    assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))
  }

  @Test
  fun `a start whose guest copy cannot be deleted shows the retry screen and no guest`() = runTest {
    val bed = movedBed(intent = true)
    bed.faults.failing = { it == Dataset.Guest }

    bed.transitions.start()
    bed.settle()

    val failed = assertIs<TransitionState.Failed>(bed.transitions.state.value)
    assertEquals(TransitionKind.Startup, failed.kind)
    bed.assertNoInteractiveGuest("startup")

    bed.faults.failing = { false }
    failed.retry()
    bed.settle()

    bed.assertClaimFreeEmptyGuest("the retry")
    assertNull(bed.retained.current.recordOf(A_DATASET.subject))
  }

  @Test
  fun `startup recovery deletes the moved guest copy of an intent whatever the link is`() =
      runTest {
        val bed = movedBed(intent = true, link = AccountLink.Guest)

        bed.start()

        bed.assertClaimFreeEmptyGuest("signed out")
        assertTrue(bed.files.exists(A_DATASET))
        assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))
      }

  // ---- no signal for what is not due --------------------------------------------------------

  @Test
  fun `an unreadable store is nothing due and signals and reports nothing`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.files.writeDatabase(A_DATASET)
    bed.retained.failReads(DataError.Local(IOException("store")))

    assertFalse(bed.finisher.finish(A_DATASET.subject))

    assertTrue(bed.reports.failures.isEmpty())
    assertTrue(bed.failureSignals.isEmpty())
  }

  @Test
  fun `a start with an unreadable store reports and signals nothing`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.files.writeDatabase(A_DATASET)
    bed.retained.failReads(DataError.Local(IOException("store")))

    bed.start()

    assertIs<StartupSelection.GuestWithError>(bed.selection)
    assertTrue(bed.reports.failures.isEmpty())
    assertTrue(bed.failureSignals.isEmpty())
  }

  @Test
  fun `a gate that another holder took first stays held when the write fails`() = runTest {
    val bed = bed(retainedOf(recordA())).start()
    bed.fixture.gate.hold(A_DATASET.subject)
    bed.retained.failErasedElsewhereMarks = true

    bed.request()

    assertTrue(bed.fixture.gate.isHeld(A_DATASET.subject))
  }

  @Test
  fun `the open policy refuses a record that carries the intent`() = runTest {
    val bed = bed(retainedOf(recordA()), AccountLink.Guest)
    bed.files.writeDatabase(A_DATASET)
    bed.retained.markErasedElsewhere(A_DATASET.subject, setOf(A_DATASET.id), null)

    val failure = assertIs<DataOutcome.Failure>(bed.fixture.controller.open(A_DATASET))

    assertIs<DataError.ErasePendingException>(failure.error)
    assertTrue(bed.fixture.bootstrapped.isEmpty())
  }

  // ---- the sink -----------------------------------------------------------------------------

  @Test
  fun `a request in the background only writes the intent and holds the gate`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.files.writeDatabase(A_DATASET)
    bed.start()
    bed.fixture.foreground.set(false)
    val epoch = (bed.fixture.controller.active.value as ActiveDataset.Open).session.epoch

    bed.request()

    assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))
    assertTrue(bed.fixture.gate.isHeld(A_DATASET.subject))
    assertEquals(A_DATASET, bed.fixture.openDataset())
    assertEquals(epoch, (bed.fixture.controller.active.value as ActiveDataset.Open).session.epoch)
    assertTrue(bed.files.exists(A_DATASET))
    assertEquals(emptyList(), bed.reached)

    bed.fixture.foreground.set(true)
    bed.settle()

    assertFalse(bed.files.exists(A_DATASET))
    assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
    assertFalse(bed.fixture.gate.isHeld(A_DATASET.subject))
  }

  @Test
  fun `two requests are one write and one erase`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.files.writeDatabase(A_DATASET)
    bed.start()
    bed.fixture.foreground.set(false)

    bed.reaction.requested(A_DATASET, setOf(A_DATASET.id), "Pixel 8")
    bed.reaction.requested(A_DATASET, setOf(A_DATASET.id, A_FORMER.id), "Galaxy")
    bed.settle()

    assertEquals(1, bed.retained.markErasedElsewhereCalls)
    assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))

    bed.fixture.foreground.set(true)
    bed.settle()

    assertEquals(STEPS, bed.reached)
  }

  @Test
  fun `a failed write of the intent leaves the gate as it was`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.files.writeDatabase(A_DATASET)
    bed.start()
    bed.retained.failErasedElsewhereMarks = true

    bed.request()

    assertNull(bed.intentOf(A_DATASET))
    assertFalse(bed.fixture.gate.isHeld(A_DATASET.subject))
    assertEquals(A_DATASET, bed.fixture.openDataset())
  }

  @Test
  fun `a hold taken after a forced release is not leaked when the write does not apply`() =
      runTest {
        val bed = bed(retainedOf(recordA()))
        bed.files.writeDatabase(A_DATASET)
        bed.start()
        bed.fixture.foreground.set(false)
        bed.retained.failErasedElsewhereMarks = true

        bed.reaction.requested(A_DATASET, setOf(A_DATASET.id), "Pixel 8")
        bed.fixture.gate.release(A_DATASET.subject)
        bed.reaction.requested(A_DATASET, setOf(A_DATASET.id), "Pixel 8")
        bed.settle()

        assertFalse(bed.fixture.gate.isHeld(A_DATASET.subject))
      }

  // ---- the failure path ---------------------------------------------------------------------

  @Test
  fun `a failure publishes nothing blocking, signals once, keeps the intent and retry finishes it`() =
      runTest {
        val bed = bed(retainedOf(recordA()))
        bed.files.writeDatabase(A_DATASET)
        bed.start()
        bed.atCheckpoint = {
          if (it == ErasureSteps.checkpoint(ErasureSteps.LocalFiles)) throw IOException("disk")
        }

        bed.request()

        assertEquals(1, bed.failureSignals.size)
        assertTrue(bed.states.none { it is TransitionState.Failed })
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
        assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.intentOf(A_DATASET))
        assertNull(bed.retained.pendingNotice)
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        val report = bed.reports.failures.single()
        assertEquals(DataOperation.ERASED_ELSEWHERE, report.first)
        assertNull(report.second.cause)
        listOf("Pixel", A_DATASET.subject, A_DATASET.id.value, "disk").forEach {
          assertFalse(it in report.second.message.orEmpty(), it)
        }

        bed.atCheckpoint = {}
        bed.reaction.retry()
        bed.settle()

        assertNull(bed.retained.current.recordOf(A_DATASET.subject))
        assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertEquals(1, bed.failureSignals.size)
        assertTrue(bed.states.none { it is TransitionState.Failed })
      }

  @Test
  fun `a reaction that draws no progress still publishes its working state to the host only`() =
      runTest {
        val bed = bed(retainedOf(recordA()))
        bed.files.writeDatabase(A_DATASET)
        bed.start()

        bed.request()

        assertTrue(bed.states.any { it == TransitionState.Working(TransitionKind.ErasedElsewhere) })
        assertTrue(TransitionKind.ErasedElsewhere.ownsItsProgress)
      }

  // ---- startup ------------------------------------------------------------------------------

  @Test
  fun `a start with the intent and the file already gone finishes the reaction and never reports a missing file`() =
      runTest {
        val bed = bed(retainedOf(recordA(former = A_FORMER)))
        bed.retained.markErasedElsewhere(A_DATASET.subject, setOf(A_DATASET.id), "Pixel 8")
        assertFalse(bed.files.exists(A_DATASET))

        bed.start()

        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGuest(false)),
            bed.transitions.state.value,
        )
        assertTrue(
            bed.states.none {
              (it as? TransitionState.Idle)?.selection is StartupSelection.GuestWithError
            }
        )
        assertNull(bed.retained.current.recordOf(A_DATASET.subject))
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertNull(bed.retained.signOutOwed)
        assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertTrue(bed.failureSignals.isEmpty())
      }

  @Test
  fun `a start after the clear finishes the sign-out and keeps the notice`() = runTest {
    val bed = bed(RetainedState.Empty)
    bed.retained.signOutOwed = A_DATASET.subject
    bed.retained.pendingNotice = ErasedElsewhereNotice("Pixel 8")

    bed.start()

    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
    assertNull(bed.retained.signOutOwed)
    assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(false)),
        bed.transitions.state.value,
    )
  }

  @Test
  fun `the notice is cleared only by acknowledging it`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.files.writeDatabase(A_DATASET)
    bed.start()
    bed.request()
    bed.transitions.signOut().join()
    bed.settle()
    assertEquals(ErasedElsewhereNotice("Pixel 8"), bed.retained.pendingNotice)

    bed.retained.acknowledgeErasedElsewhere()

    assertNull(bed.retained.pendingNotice)
  }

  // ---- selection ----------------------------------------------------------------------------

  @Test
  fun `selection finishes an intent before the file check and before opening Google`() {
    val record = recordA().copy(erasedElsewhere = ErasedElsewhereIntent(null))
    val state = retainedOf(record, recordB())

    fun select(link: AccountLink, exists: Boolean) =
        selectStartup(
            DataOutcome.Success(link),
            DataOutcome.Success(state),
            guestHasUserData = true,
            signOutPending = DataOutcome.Success(null),
            googleFileExists = { exists },
        )

    assertEquals(StartupSelection.FinishErasedElsewhere(record), select(TEST_GOOGLE_LINK, true))
    assertEquals(StartupSelection.FinishErasedElsewhere(record), select(TEST_GOOGLE_LINK, false))
    assertEquals(
        StartupSelection.OpenGoogle(B_DATASET, offerMergeGuest = true),
        select(AccountLink.Google(ACCOUNT_B), true),
    )
    assertEquals(
        StartupSelection.OpenGuest(offerAssociation = false),
        selectStartup(
            DataOutcome.Success(TEST_GOOGLE_LINK),
            DataOutcome.Success(state),
            false,
            DataOutcome.Success(A_DATASET.subject),
        ) {
          true
        },
    )
  }

  @Test
  fun `the selection and the notice of a reaction carry no account or device identifier`() {
    val record = recordA().copy(erasedElsewhere = ErasedElsewhereIntent("Pixel 8"))

    val shown = StartupSelection.FinishErasedElsewhere(record).toString()

    assertFalse(
        TEST_GOOGLE_ACCOUNT.subject in shown || A_DATASET.id.value in shown || "Pixel" in shown
    )
  }
}
