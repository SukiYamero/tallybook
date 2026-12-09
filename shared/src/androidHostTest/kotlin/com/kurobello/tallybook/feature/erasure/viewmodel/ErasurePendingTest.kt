package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ErasurePendingTest {
  private val gateway = FakeErasureGateway()
  private val foreground = AppForeground().apply { set(true) }

  private fun TestScope.viewModel() =
      ErasureViewModel(gateway, foreground, backgroundScope).also { runCurrent() }

  private fun TestScope.sheetOf(viewModel: ErasureViewModel): PendingSheet? {
    runCurrent()
    return viewModel.uiState.value.pendingSheet
  }

  private fun TestScope.setForeground(value: Boolean) {
    foreground.set(value)
    runCurrent()
  }

  private fun TestScope.effectsOf(viewModel: ErasureViewModel): List<ErasureEffect> {
    val received = mutableListOf<ErasureEffect>()
    viewModel.effects.onEach { received += it }.launchIn(backgroundScope)
    runCurrent()
    return received
  }

  @Test
  fun `nothing pending shows nothing`() = runTest {
    val viewModel = viewModel()

    assertNull(sheetOf(viewModel))
    assertTrue(viewModel.pending.value.isEmpty())
  }

  @Test
  fun `a pending erasure of the linked account lists the owner as signed in`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    gateway.transition.value = TransitionState.Idle(StartupSelection.ErasePending(A_DATASET))
    val viewModel = viewModel()

    assertEquals(listOf(PendingErase(A_DATASET, true, true)), viewModel.pending.value)
    val sheet = assertNotNull(sheetOf(viewModel))
    assertEquals(A_DATASET, sheet.entry.owner)
    assertNull(sheet.problem)
  }

  @Test
  fun `the sheet shows once per foreground and Ahora no holds until the next one`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()
    assertNotNull(sheetOf(viewModel))

    viewModel.notNow()
    assertNull(sheetOf(viewModel))

    // Unrelated changes in the same foreground do not bring it back.
    gateway.network.value = false
    gateway.transition.value = TransitionState.Idle(null)
    assertNull(sheetOf(viewModel))

    setForeground(false)
    assertNull(sheetOf(viewModel))
    setForeground(true)
    assertNotNull(sheetOf(viewModel))
  }

  @Test
  fun `an erasure pending while another account is linked shows the sheet once per foreground`() =
      runTest {
        gateway.linkedSubject.value = B_DATASET.subject
        gateway.markedOwners.value = listOf(A_DATASET)
        gateway.transition.value =
            TransitionState.Idle(StartupSelection.OpenGoogle(B_DATASET, false))
        val viewModel = viewModel()

        val sheet = assertNotNull(sheetOf(viewModel))
        assertEquals(
            PendingErase(A_DATASET, ownerSignedIn = false, isActiveSelection = false),
            sheet.entry,
        )

        viewModel.notNow()
        assertNull(sheetOf(viewModel))
        setForeground(false)
        setForeground(true)
        assertNotNull(sheetOf(viewModel))
        assertEquals(0, gateway.reauthOwners.size)
        assertEquals(0, gateway.eraseCalls)
        assertEquals(
            TransitionState.Idle(StartupSelection.OpenGoogle(B_DATASET, false)),
            gateway.transition.value,
        )
      }

  @Test
  fun `with the owner not signed in retry does nothing and signInAsOwner opens the sign-in`() =
      runTest {
        gateway.linkedSubject.value = B_DATASET.subject
        gateway.markedOwners.value = listOf(A_DATASET)
        val viewModel = viewModel()
        val effects = effectsOf(viewModel)
        assertNotNull(sheetOf(viewModel))

        viewModel.retry()
        runCurrent()
        assertEquals(0, gateway.reauthOwners.size)
        assertEquals(0, gateway.eraseCalls)
        assertEquals(ErasureStep.Idle, viewModel.uiState.value.step)
        assertTrue(effects.isEmpty())

        viewModel.signInAsOwner()
        runCurrent()

        assertEquals(listOf<ErasureEffect>(ErasureEffect.OpenSignIn), effects)
        // The sign-in opens over the sheet, so the sheet waits for the next foreground.
        assertNull(sheetOf(viewModel))
        assertEquals(0, gateway.eraseCalls)
      }

  @Test
  fun `signInAsOwner does nothing when the linked account is the pending one`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()
    val effects = effectsOf(viewModel)

    viewModel.signInAsOwner()
    runCurrent()

    assertTrue(effects.isEmpty())
    assertNotNull(sheetOf(viewModel))
  }

  @Test
  fun `retry authenticates the owner and then resumes the erasure`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val reauth = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    gateway.reauthResult = { reauth.await() }
    val viewModel = viewModel()
    assertNotNull(sheetOf(viewModel))

    viewModel.retry()
    viewModel.retry()
    runCurrent()
    assertEquals(ErasureStep.Authenticating, viewModel.uiState.value.step)
    assertNull(viewModel.uiState.value.pendingSheet)
    assertEquals(0, gateway.eraseCalls)

    reauth.complete(GoogleAccessResult.Success(ACCOUNT_A))
    runCurrent()

    assertEquals(listOf(A_DATASET), gateway.reauthOwners)
    assertEquals(1, gateway.eraseCalls)
    assertEquals(ErasureStep.Done(ErasureMessage.Erased), viewModel.uiState.value.step)
  }

  @Test
  fun `a cancelled or wrong-account retry erases nothing and the sheet returns`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()

    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.Cancelled) }
    viewModel.retry()
    val cancelled = assertNotNull(sheetOf(viewModel))
    assertNull(cancelled.problem)

    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch) }
    viewModel.retry()
    val wrong = assertNotNull(sheetOf(viewModel))
    assertEquals(ErasureProblem.WrongAccount, wrong.problem)

    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.CleanupPending) }
    viewModel.retry()
    val retryable = assertNotNull(sheetOf(viewModel))
    assertEquals(ErasureProblem.Retryable(GoogleAccessError.CleanupPending), retryable.problem)

    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a retry that is incomplete again shows the sheet even after Ahora no`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    gateway.eraseResult =
        CompletableDeferred(ErasureOutcome.Incomplete(DriveErasureReason.StillListed))
    val viewModel = viewModel()
    viewModel.notNow()
    assertNull(sheetOf(viewModel))

    viewModel.retry()

    runCurrent()
    assertEquals(ErasureStep.Idle, viewModel.uiState.value.step)
    assertNotNull(sheetOf(viewModel))
    assertEquals(1, gateway.eraseCalls)
  }

  @Test
  fun `a retry whose link changed meanwhile erases nothing`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()
    gateway.reauthResult = {
      gateway.linkedSubject.value = B_DATASET.subject
      GoogleAccessResult.Success(ACCOUNT_A)
    }

    viewModel.retry()
    runCurrent()

    assertEquals(0, gateway.eraseCalls)
    assertEquals(ErasureStep.Idle, viewModel.uiState.value.step)
    assertFalse(viewModel.pending.value.single().ownerSignedIn)
  }

  @Test
  fun `two accounts' states do not mix`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET, B_DATASET)
    gateway.linkedSubject.value = A_DATASET.subject
    gateway.transition.value = TransitionState.Idle(StartupSelection.ErasePending(A_DATASET))
    val viewModel = viewModel()

    assertEquals(
        listOf(
            PendingErase(A_DATASET, ownerSignedIn = true, isActiveSelection = true),
            PendingErase(B_DATASET, ownerSignedIn = false, isActiveSelection = false),
        ),
        viewModel.pending.value,
    )

    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch) }
    viewModel.retry()
    val first = assertNotNull(sheetOf(viewModel))
    assertEquals(A_DATASET, first.entry.owner)
    assertEquals(ErasureProblem.WrongAccount, first.problem)
    assertEquals(listOf(A_DATASET), gateway.reauthOwners)

    viewModel.notNow()
    val second = assertNotNull(sheetOf(viewModel))
    assertEquals(B_DATASET, second.entry.owner)
    assertNull(second.problem)

    viewModel.notNow()
    assertNull(sheetOf(viewModel))
    setForeground(false)
    setForeground(true)
    assertEquals(A_DATASET, assertNotNull(sheetOf(viewModel)).entry.owner)
  }

  @Test
  fun `the sheet waits for a foreground, a settled transition and an idle flow`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    setForeground(false)
    val viewModel = viewModel()
    assertNull(sheetOf(viewModel))

    setForeground(true)
    assertNotNull(sheetOf(viewModel))

    gateway.transition.value = TransitionState.Working(TransitionKind.Switch)
    assertNull(sheetOf(viewModel))
    gateway.transition.value = TransitionState.Failed(TransitionKind.EraseGoogleAccount) {}
    assertNull(sheetOf(viewModel))
    gateway.transition.value = TransitionState.Idle(null)
    assertNotNull(sheetOf(viewModel))

    viewModel.start()
    runCurrent()
    assertIs<ErasureStep.Explain>(viewModel.uiState.value.step)
    assertNull(viewModel.uiState.value.pendingSheet)
  }

  @Test
  fun `a finished erasure clears the entry and its postponement`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()
    viewModel.notNow()
    runCurrent()

    gateway.markedOwners.value = emptyList()
    runCurrent()
    assertNull(sheetOf(viewModel))

    gateway.markedOwners.value = listOf(A_DATASET)
    assertNotNull(sheetOf(viewModel))
  }

  @Test
  fun `a pending erasure never starts a transition on its own`() = runTest {
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()
    setForeground(false)
    setForeground(true)
    assertNotNull(sheetOf(viewModel))

    assertEquals(0, gateway.preflightCalls)
    assertEquals(0, gateway.reauthOwners.size)
    assertEquals(0, gateway.eraseCalls)
  }
}
