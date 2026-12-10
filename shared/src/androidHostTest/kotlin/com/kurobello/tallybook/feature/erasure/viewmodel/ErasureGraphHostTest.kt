package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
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
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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

  private class Graph(val bed: ErasureBed, val viewModel: ErasureViewModel) {
    val effects = mutableListOf<ErasureEffect>()
  }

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
            erasure = bed.erasure,
            reauthentication =
                OwnerReauthentication(
                    picker,
                    DriveAccessVerifier { _, _ -> GoogleAccessResult.Success(Unit) },
                ),
            resumer = bed.resumer,
            network = bed.network,
        )
    val viewModel = ErasureViewModel(gateway, backgroundScope)
    val graph = Graph(bed, viewModel)
    backgroundScope.launch { viewModel.effects.collect { graph.effects += it } }
    runCurrent()
    return graph
  }

  private suspend fun FakeDrive.seedAccountFiles() {
    seedFile("base-1", SyncFileKind.Base)
    seedFile("change-1", SyncFileKind.Change)
    seedFile("change-2", SyncFileKind.Change)
  }

  private fun Graph.stepIs(predicate: (ErasureStep) -> Boolean) = predicate(viewModel.step.value)

  private suspend fun Graph.confirmErasure() {
    viewModel.start()
    bed.settleUntil("the first question") { stepIs { it is ErasureStep.ConfirmFirst } }
    viewModel.continueToFinal()
    viewModel.confirm()
  }

  @Test
  fun `the full flow from a linked session ends on the welcome screen with only the marker in Drive`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
        val bed = graph.bed
        val bRecord = bed.recordOf(ACCOUNT_B)
        val startup =
            AppStartupViewModel(bed.fixture.controller, bed.fixture.links, backgroundScope)

        graph.viewModel.start()
        bed.settleUntil("the first question") { graph.stepIs { it is ErasureStep.ConfirmFirst } }
        assertEquals(ErasureStep.ConfirmFirst(A_DATASET), graph.viewModel.step.value)
        assertEquals(0, picker.signIns)
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })

        graph.viewModel.continueToFinal()
        graph.viewModel.confirm()
        bed.settleUntil("the sign-out") {
          bed.fixture.links.state.value == DataOutcome.Success(AccountLink.Undecided) &&
              graph.stepIs { it == ErasureStep.Idle }
        }

        assertEquals(1, picker.signIns)
        assertTrue(drive.dataFileIds.isEmpty(), "Tallybook files are left: ${drive.dataFileIds}")
        assertEquals(1, drive.createdMarkerIds.size, "Drive holds only the erase marker")
        assertFalse(bed.files.exists(A_DATASET))
        assertNull(bed.recordOf(ACCOUNT_A))
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(bRecord, bed.recordOf(ACCOUNT_B))
        assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))
        assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
        assertTrue(graph.effects.isEmpty(), "nothing is shown after an erasure")
      }

  @Test
  fun `a delete that failed is finished by the automatic resume with no network change`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
        val bed = graph.bed
        bed.resumer.start()
        drive.onCall(DriveOp.Delete, 2) {
          drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }
        val signIns = picker.signIns

        graph.confirmErasure()
        bed.settleUntil("the automatic resume finished") { bed.recordOf(ACCOUNT_A) == null }

        assertTrue(drive.dataFileIds.isEmpty(), "Tallybook files are left: ${drive.dataFileIds}")
        assertEquals(signIns + 1, picker.signIns, "only the confirmation asks the person")
        assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))
        assertEquals(bed.recordOf(ACCOUNT_B), recordB(former = B_FORMER))
      }

  @Test
  fun `the wrong account at the picker erases nothing and the final question stays`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
    val bed = graph.bed
    picker.account = ACCOUNT_B

    graph.confirmErasure()
    bed.settleUntil("the refusal") { graph.effects.isNotEmpty() }

    assertEquals(
        listOf<ErasureEffect>(ErasureEffect.Problem(ErasureProblem.WrongAccount)),
        graph.effects,
    )
    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), graph.viewModel.step.value)
    assertTrue(drive.files.isNotEmpty())
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
    assertFalse(bed.recordOf(ACCOUNT_A)?.googleErasePending != null, "nothing was marked")
    assertEquals(A_DATASET, bed.fixture.openDataset())
  }

  @Test
  fun `offline the entry is not an action and the erase never starts`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val graph = graph(retainedOf(recordA(), recordB(former = B_FORMER)), drive)
    val bed = graph.bed

    bed.network.available.value = false
    runCurrent()
    graph.viewModel.start()
    runCurrent()

    assertFalse(graph.viewModel.available.value)
    assertEquals(ErasureStep.Idle, graph.viewModel.step.value)
    assertEquals(0, picker.signIns)
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
  }

  @Test
  fun `a resume that completes while the final question is up closes it with no message`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val graph = graph(retainedOf(recordA(marked = ERASURE_PLAN_A), recordB()), drive)
        val bed = graph.bed
        graph.viewModel.start()
        bed.settleUntil("the first question") { graph.stepIs { it is ErasureStep.ConfirmFirst } }
        graph.viewModel.continueToFinal()
        runCurrent()
        assertEquals(ErasureStep.ConfirmFinal(A_DATASET), graph.viewModel.step.value)

        bed.resumer.start()
        bed.settleUntil("the resume ended") { bed.recordOf(ACCOUNT_A) == null }
        bed.settleUntil("the question closed") { graph.stepIs { it == ErasureStep.Idle } }

        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertTrue(graph.effects.isEmpty(), "${graph.effects}")
      }

  @Test
  fun `a record and link that vanish while the first question is up close it with no message`() =
      runTest {
        val graph = graph(retainedOf(recordA(), recordB()))
        val bed = graph.bed
        graph.viewModel.start()
        bed.settleUntil("the first question") { graph.stepIs { it is ErasureStep.ConfirmFirst } }

        bed.fixture.retained.set(retainedOf(recordB()))
        bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)

        bed.settleUntil("the question closed") { graph.stepIs { it == ErasureStep.Idle } }
        assertTrue(graph.effects.isEmpty(), "${graph.effects}")
      }

  @Test
  fun `a link that moves to another account closes the questions of the first one`() = runTest {
    val graph = graph(retainedOf(recordA(), recordB()))
    val bed = graph.bed
    graph.viewModel.start()
    bed.settleUntil("the first question") { graph.stepIs { it is ErasureStep.ConfirmFirst } }
    graph.viewModel.continueToFinal()
    runCurrent()
    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), graph.viewModel.step.value)

    bed.fixture.links.state.value = linkOf(ACCOUNT_B)

    bed.settleUntil("the question closed") { graph.stepIs { it == ErasureStep.Idle } }
    assertTrue(graph.effects.isEmpty(), "${graph.effects}")
  }

  @Test
  fun `the entry is offered only for a linked account that has a record`() = runTest {
    val graph = graph(retainedOf(recordA(), recordB()))
    val bed = graph.bed
    graph.bed.settleUntil("the entry is offered") { graph.viewModel.offered.value }

    bed.fixture.retained.set(retainedOf(recordB()))
    bed.settleUntil("the entry is withdrawn") { !graph.viewModel.offered.value }

    bed.fixture.retained.set(retainedOf(recordA(), recordB()))
    bed.settleUntil("the entry is offered again") { graph.viewModel.offered.value }

    bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    bed.settleUntil("the entry is withdrawn without a link") { !graph.viewModel.offered.value }
  }
}
