package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.OwnerReauthentication
import com.kurobello.tallybook.core.data.dataset.ERASURE_PLAN_A
import com.kurobello.tallybook.core.data.dataset.ErasureBed
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_B
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_FORMER
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_ROW
import com.kurobello.tallybook.core.data.dataset.RetainedState
import com.kurobello.tallybook.core.data.dataset.linkOf
import com.kurobello.tallybook.core.data.dataset.newFakeDrive
import com.kurobello.tallybook.core.data.dataset.recordA
import com.kurobello.tallybook.core.data.dataset.recordB
import com.kurobello.tallybook.core.data.dataset.retainedOf
import com.kurobello.tallybook.core.data.dataset.seedFile
import com.kurobello.tallybook.core.data.sync.dataFileIds
import com.kurobello.tallybook.core.data.sync.simulation.DriveEvent
import com.kurobello.tallybook.core.data.sync.simulation.DriveFault
import com.kurobello.tallybook.core.data.sync.simulation.DriveOp
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.SyncFileKind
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The person's Google account picker: signs in as [account] and grants Drive access. */
private class PickedAccount(var account: GoogleAccount) : GoogleAccessClient {
  var signIns = 0
    private set

  override val isAvailable = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> {
    signIns++
    return GoogleAccessResult.Success(account)
  }

  override suspend fun authorizeDrive(account: GoogleAccount) =
      GoogleAccessResult.Success(DriveAccessGrant("seed", GoogleScopes.driveAccess))

  override suspend fun driveToken(account: GoogleAccount) = authorizeDrive(account)

  override suspend fun invalidate(grant: DriveAccessGrant) = Unit

  override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)
}

/**
 * The erasure view model over the real graph: the real `SessionErasureGateway`,
 * `DatasetTransitions`, `GoogleAccountErasure`, retained store, files and gate, with a fake Drive
 * and a fake account picker as the only outside world.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ErasureGraphHostTest {
  private lateinit var directory: File
  private val beds = mutableListOf<ErasureBed>()
  private val picker = PickedAccount(ACCOUNT_A)

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("erasure-graph").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach(ErasureBed::close)
    directory.deleteRecursively()
  }

  private class Graph(val bed: ErasureBed, val viewModel: ErasureViewModel)

  private fun TestScope.graph(
      state: RetainedState,
      drive: FakeDrive = newFakeDrive(),
      linkedAs: GoogleAccount = ACCOUNT_A,
  ): Graph {
    val bed = ErasureBed(this, directory, state, drive).also { beds += it }
    state.records.forEach { bed.seed(it.dataset, if (it.dataset == A_DATASET) A_ROW else B_ROW) }
    bed.fixture.links.state.value = linkOf(linkedAs)
    bed.start()
    val gateway =
        SessionErasureGateway(
            transitions = bed.transitions,
            erasure = bed.erasure,
            reauthentication =
                OwnerReauthentication(
                    picker,
                    DriveAccessVerifier { _, _ -> GoogleAccessResult.Success(Unit) },
                ),
            retained = bed.retained,
            accountLinks = bed.fixture.links,
            network = bed.network,
        )
    val viewModel = ErasureViewModel(gateway, bed.fixture.foreground, backgroundScope)
    runCurrent()
    return Graph(bed, viewModel)
  }

  private suspend fun FakeDrive.seedAccountFiles() {
    seedFile("base-1", SyncFileKind.Base)
    seedFile("change-1", SyncFileKind.Change)
    seedFile("change-2", SyncFileKind.Change)
  }

  private fun Graph.stepIs(predicate: (ErasureStep) -> Boolean) =
      predicate(viewModel.uiState.value.step)

  private suspend fun Graph.confirmErasure() {
    viewModel.start()
    bed.settleUntil("the confirmation") { stepIs { it is ErasureStep.Explain } }
    viewModel.continueToFinal()
    viewModel.confirm()
  }

  @Test
  fun `the full flow from a linked session ends with a clean guest, an empty drive and the other account intact`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
        val bed = graph.bed
        val bRecord = bed.recordOf(ACCOUNT_B)

        graph.viewModel.start()
        bed.settleUntil("the confirmation") { graph.stepIs { it is ErasureStep.Explain } }
        val explain = assertIs<ErasureStep.Explain>(graph.viewModel.uiState.value.step)
        assertEquals(A_DATASET, explain.owner)
        assertEquals(ACCOUNT_A.email, explain.email)
        assertEquals(0, picker.signIns)
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })

        graph.viewModel.continueToFinal()
        graph.viewModel.confirm()
        bed.settleUntil("the completion") { graph.stepIs { it is ErasureStep.Done } }

        assertEquals(ErasureStep.Done(ErasureMessage.Erased), graph.viewModel.uiState.value.step)
        assertEquals(1, picker.signIns)
        assertTrue(drive.dataFileIds.isEmpty(), "Tallybook files are left: ${drive.dataFileIds}")
        assertFalse(bed.files.exists(A_DATASET))
        assertNull(bed.recordOf(ACCOUNT_A))
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(bRecord, bed.recordOf(ACCOUNT_B))
        assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))
        assertTrue(graph.viewModel.pending.value.isEmpty())
        assertNull(graph.viewModel.uiState.value.pendingSheet)

        graph.viewModel.dismissResult()
        runCurrent()
        assertEquals(ErasureStep.Idle, graph.viewModel.uiState.value.step)
      }

  @Test
  fun `a delete that failed shows the pending sheet and Reintentar completes the erasure`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
        val bed = graph.bed
        drive.onCall(DriveOp.Delete, 2) {
          drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        graph.confirmErasure()
        bed.settleUntil("the pending sheet") { graph.viewModel.uiState.value.pendingSheet != null }

        val sheet = assertNotNull(graph.viewModel.uiState.value.pendingSheet)
        assertEquals(A_DATASET, sheet.entry.owner)
        assertTrue(sheet.entry.ownerSignedIn)
        assertEquals(ErasureStep.Idle, graph.viewModel.uiState.value.step)
        assertEquals(true, bed.recordOf(ACCOUNT_A)?.googleErasePending != null)
        assertTrue(drive.files.isNotEmpty())
        val signIns = picker.signIns

        graph.viewModel.retry()
        bed.settleUntil("the completion") { graph.stepIs { it is ErasureStep.Done } }

        assertEquals(ErasureStep.Done(ErasureMessage.Erased), graph.viewModel.uiState.value.step)
        assertEquals(signIns + 1, picker.signIns, "the retry authenticates the owner again")
        assertTrue(drive.dataFileIds.isEmpty())
        assertNull(bed.recordOf(ACCOUNT_A))
        assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))
        assertNull(graph.viewModel.uiState.value.pendingSheet)
      }

  @Test
  fun `a pending erasure of another account leaves the linked dataset open and asks to sign in`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val graph =
            graph(
                retainedOf(recordA(marked = ERASURE_PLAN_A), recordB(former = B_FORMER)),
                drive,
                linkedAs = ACCOUNT_B,
            )
        val bed = graph.bed
        val aFilesBefore = bed.files.exists(A_DATASET)

        runCurrent()
        val sheet = assertNotNull(graph.viewModel.uiState.value.pendingSheet)

        assertEquals(A_DATASET, sheet.entry.owner)
        assertFalse(sheet.entry.ownerSignedIn)
        assertFalse(sheet.entry.isActiveSelection)
        assertEquals(B_DATASET, bed.fixture.openDataset())
        assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))

        graph.viewModel.retry()
        runCurrent()
        assertEquals(0, picker.signIns)
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })

        graph.viewModel.signInAsOwner()
        bed.settleUntil("the sign-out") {
          bed.fixture.links.state.value == DataOutcome.Success(AccountLink.Undecided)
        }

        assertEquals(aFilesBefore, bed.files.exists(A_DATASET))
        assertEquals(true, bed.recordOf(ACCOUNT_A)?.googleErasePending != null)
        assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))
        assertEquals(bed.recordOf(ACCOUNT_B), recordB(former = B_FORMER))
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })
        assertEquals(0, picker.signIns)
      }

  @Test
  fun `the wrong account at the picker erases nothing and the confirmation stays`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
    val bed = graph.bed
    picker.account = ACCOUNT_B

    graph.confirmErasure()
    bed.settleUntil("the refusal") {
      (graph.viewModel.uiState.value.step as? ErasureStep.Explain)?.problem != null
    }

    val explain = assertIs<ErasureStep.Explain>(graph.viewModel.uiState.value.step)
    assertEquals(ErasureProblem.WrongAccount, explain.problem)
    assertTrue(drive.files.isNotEmpty())
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
    assertFalse(bed.recordOf(ACCOUNT_A)?.googleErasePending != null, "nothing was marked")
    assertEquals(A_DATASET, bed.fixture.openDataset())
  }
}
