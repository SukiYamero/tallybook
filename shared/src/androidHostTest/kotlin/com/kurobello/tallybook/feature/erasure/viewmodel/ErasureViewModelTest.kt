package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val PROTECTED_AND_MOVED = RetainedFacts(true, GuestCopyState.Moved)

@OptIn(ExperimentalCoroutinesApi::class)
class ErasureViewModelTest {
  private val gateway = FakeErasureGateway()
  private val foreground = AppForeground().apply { set(true) }

  private fun TestScope.viewModel() =
      ErasureViewModel(gateway, foreground, backgroundScope).also { runCurrent() }

  private fun TestScope.stepOf(viewModel: ErasureViewModel): ErasureStep {
    runCurrent()
    return viewModel.uiState.value.step
  }

  private fun TestScope.openConfirmation(viewModel: ErasureViewModel) {
    viewModel.start()
    runCurrent()
    viewModel.continueToFinal()
    runCurrent()
  }

  @Test
  fun `start explains with the facts of the preflight`() = runTest {
    gateway.facts = PROTECTED_AND_MOVED
    val viewModel = viewModel()

    viewModel.start()

    val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    assertEquals(A_DATASET, explain.owner)
    assertEquals(PROTECTED_AND_MOVED, explain.facts)
    assertTrue(explain.canContinue)
    assertNull(explain.problem)
    assertEquals(0, gateway.eraseCalls)
    assertEquals(0, gateway.reauthOwners.size)
  }

  @Test
  fun `the guest copy flag follows every state of the guest claim`() = runTest {
    val expected =
        mapOf(
            GuestCopyState.NotPending to false,
            GuestCopyState.Moved to true,
            GuestCopyState.Diverged to true,
            GuestCopyState.Unknown to true,
        )
    for ((state, erasesGuest) in expected) {
      gateway.facts = RetainedFacts(false, state)
      val viewModel = viewModel()
      viewModel.start()
      runCurrent()
      val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
      assertEquals(erasesGuest, explain.erasesGuestCopy, "explain $state")

      viewModel.continueToFinal()
      val confirmation = assertIs<ErasureStep.ConfirmFinal>(stepOf(viewModel))
      assertEquals(erasesGuest, confirmation.erasesGuestCopy, "confirm $state")
      assertEquals(RetainedFacts(false, state), confirmation.facts)
      viewModel.cancel()
      viewModel.cancel()
      runCurrent()
    }
  }

  @Test
  fun `the confirmation carries the protected copy fact`() = runTest {
    gateway.facts = RetainedFacts(hasProtectedCopy = true, guestCopy = GuestCopyState.NotPending)
    val viewModel = viewModel()

    openConfirmation(viewModel)

    val confirmation = assertIs<ErasureStep.ConfirmFinal>(stepOf(viewModel))
    assertEquals(true, confirmation.facts?.hasProtectedCopy)
    assertFalse(confirmation.erasesGuestCopy)
  }

  @Test
  fun `offline disables continue and the monitor re-enables it with the facts`() = runTest {
    gateway.network.value = false
    gateway.facts = PROTECTED_AND_MOVED
    val viewModel = viewModel()

    viewModel.start()
    val offline = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    assertEquals(ErasureBlock.Offline, offline.block)
    assertFalse(offline.canContinue)
    assertNull(offline.facts)
    viewModel.continueToFinal()
    assertEquals(offline, stepOf(viewModel))

    gateway.network.value = true
    val online = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    assertNull(online.block)
    assertTrue(online.canContinue)
    assertEquals(PROTECTED_AND_MOVED, online.facts)

    gateway.network.value = false
    assertEquals(ErasureBlock.Offline, assertIs<ErasureStep.Explain>(stepOf(viewModel)).block)
  }

  @Test
  fun `a connectivity change with no confirmation open reads nothing`() = runTest {
    val viewModel = viewModel()
    val calls = gateway.preflightCalls

    gateway.network.value = false
    gateway.network.value = true
    runCurrent()

    assertEquals(calls, gateway.preflightCalls)
    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `a preflight that cannot continue names its reason`() = runTest {
    val reasons =
        mapOf(
            ErasePreflight.NotSignedInAsOwner to ErasureBlock.NotSignedInAsOwner,
            ErasePreflight.NoRetained to ErasureBlock.NoRetained,
            ErasePreflight.Offline to ErasureBlock.Offline,
        )
    for ((preflight, block) in reasons) {
      gateway.preflightResult = { preflight }
      val viewModel = viewModel()
      viewModel.start()
      val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
      assertEquals(block, explain.block, "$preflight")
      assertFalse(explain.canContinue)
      assertFalse(explain.erasesGuestCopy)
      viewModel.cancel()
      assertEquals(ErasureStep.Idle, stepOf(viewModel))
    }
  }

  @Test
  fun `an unreadable store is the generic failure and nothing is pending`() = runTest {
    gateway.preflightResult = { ErasePreflight.LocalStorage }
    val viewModel = viewModel()

    viewModel.start()

    assertEquals(ErasureStep.Done(ErasureMessage.CouldNotStart), stepOf(viewModel))
    assertTrue(viewModel.pending.value.isEmpty())
    viewModel.dismissResult()
    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `cancelling steps back one question at a time`() = runTest {
    val viewModel = viewModel()
    viewModel.start()
    val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    viewModel.continueToFinal()
    assertIs<ErasureStep.ConfirmFinal>(stepOf(viewModel))

    viewModel.cancel()
    assertEquals(explain, stepOf(viewModel))
    viewModel.cancel()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(0, gateway.reauthOwners.size)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `confirming authenticates the owner and then erases`() = runTest {
    val viewModel = viewModel()
    openConfirmation(viewModel)

    viewModel.confirm()

    assertEquals(ErasureStep.Done(ErasureMessage.Erased), stepOf(viewModel))
    assertEquals(listOf(A_DATASET), gateway.reauthOwners)
    assertEquals(1, gateway.eraseCalls)
    viewModel.dismissResult()
    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `the steps pass through authenticating and running`() = runTest {
    val reauth = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    gateway.reauthResult = { reauth.await() }
    gateway.eraseResult = CompletableDeferred()
    val viewModel = viewModel()
    openConfirmation(viewModel)

    viewModel.confirm()
    assertEquals(ErasureStep.Authenticating, stepOf(viewModel))
    assertEquals(0, gateway.eraseCalls)

    reauth.complete(GoogleAccessResult.Success(ACCOUNT_A))
    assertEquals(ErasureStep.Running, stepOf(viewModel))
    assertEquals(1, gateway.eraseCalls)

    gateway.eraseResult.complete(ErasureOutcome.Erased)
    assertEquals(ErasureStep.Done(ErasureMessage.Erased), stepOf(viewModel))
  }

  @Test
  fun `a cancelled authentication returns to the same confirmation and erases nothing`() = runTest {
    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.Cancelled) }
    val viewModel = viewModel()
    viewModel.start()
    val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    viewModel.continueToFinal()
    runCurrent()

    viewModel.confirm()

    assertEquals(explain, stepOf(viewModel))
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `the wrong account is refused and nothing is erased`() = runTest {
    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch) }
    val viewModel = viewModel()
    openConfirmation(viewModel)

    viewModel.confirm()

    val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    assertEquals(ErasureProblem.WrongAccount, explain.problem)
    assertTrue(explain.canContinue)
    assertEquals(0, gateway.eraseCalls)
    assertEquals(1, gateway.preflightCalls)
  }

  @Test
  fun `an unfinished check or a network failure is retryable and never the wrong account`() =
      runTest {
        for (error in listOf(GoogleAccessError.CleanupPending, GoogleAccessError.Network)) {
          val erased = gateway.eraseCalls
          gateway.reauthResult = { GoogleAccessResult.Failure(error) }
          val viewModel = viewModel()
          openConfirmation(viewModel)

          viewModel.confirm()

          val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
          assertEquals(ErasureProblem.Retryable(error), explain.problem)
          assertEquals(erased, gateway.eraseCalls)

          gateway.reauthResult = { GoogleAccessResult.Success(ACCOUNT_A) }
          viewModel.continueToFinal()
          runCurrent()
          viewModel.confirm()
          assertEquals(ErasureStep.Done(ErasureMessage.Erased), stepOf(viewModel))
          viewModel.dismissResult()
          runCurrent()
          gateway.eraseResult = CompletableDeferred(ErasureOutcome.Erased)
        }
      }

  @Test
  fun `every other access error keeps the existing error mapping`() = runTest {
    val others =
        GoogleAccessError.entries -
            setOf(
                GoogleAccessError.Cancelled,
                GoogleAccessError.IdentityMismatch,
                GoogleAccessError.CleanupPending,
                GoogleAccessError.Network,
            )
    for (error in others) {
      gateway.reauthResult = { GoogleAccessResult.Failure(error) }
      val viewModel = viewModel()
      openConfirmation(viewModel)

      viewModel.confirm()

      val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
      assertEquals(ErasureProblem.Access(error), explain.problem, "$error")
      viewModel.cancel()
      runCurrent()
    }
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `each tap fires once`() = runTest {
    val reauth = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    gateway.reauthResult = { reauth.await() }
    gateway.eraseResult = CompletableDeferred()
    val viewModel = viewModel()

    viewModel.start()
    viewModel.start()
    runCurrent()
    assertEquals(1, gateway.preflightCalls)

    viewModel.continueToFinal()
    viewModel.continueToFinal()
    runCurrent()
    viewModel.confirm()
    viewModel.confirm()
    runCurrent()
    assertEquals(1, gateway.reauthOwners.size)

    reauth.complete(GoogleAccessResult.Success(ACCOUNT_A))
    runCurrent()
    viewModel.confirm()
    viewModel.cancel()
    viewModel.start()
    runCurrent()

    assertEquals(1, gateway.eraseCalls)
    assertEquals(2, gateway.preflightCalls)
    assertEquals(ErasureStep.Running, stepOf(viewModel))
  }

  @Test
  fun `facts that changed since the confirmation return to it and erase nothing`() = runTest {
    val viewModel = viewModel()
    openConfirmation(viewModel)
    gateway.facts = RetainedFacts(hasProtectedCopy = true, guestCopy = GuestCopyState.Diverged)

    viewModel.confirm()

    val explain = assertIs<ErasureStep.Explain>(stepOf(viewModel))
    assertEquals(gateway.facts, explain.facts)
    assertTrue(explain.erasesGuestCopy)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a preflight that turned offline after authenticating returns to the blocked confirmation`() =
      runTest {
        val viewModel = viewModel()
        openConfirmation(viewModel)
        gateway.network.value = false
        runCurrent()

        viewModel.confirm()

        assertEquals(ErasureBlock.Offline, assertIs<ErasureStep.Explain>(stepOf(viewModel)).block)
        assertEquals(0, gateway.eraseCalls)
      }

  @Test
  fun `a refused erasure shows its matching message and nothing is pending`() = runTest {
    val refusals =
        mapOf<ErasureRefusal, ErasureMessage>(
            ErasureRefusal.LocalStorage to ErasureMessage.CouldNotStart,
            ErasureRefusal.NoRetained to ErasureMessage.CouldNotStart,
            ErasureRefusal.Offline to ErasureMessage.Offline,
            ErasureRefusal.NotSignedInAsOwner to ErasureMessage.NotSignedInAsOwner,
            ErasureRefusal.DriveUnavailable(GoogleAccessError.ConsentRequired) to
                ErasureMessage.DriveAccess(GoogleAccessError.ConsentRequired),
        )
    for ((refusal, message) in refusals) {
      gateway.eraseResult = CompletableDeferred(ErasureOutcome.Refused(refusal))
      val viewModel = viewModel()
      openConfirmation(viewModel)

      viewModel.confirm()

      assertEquals(ErasureStep.Done(message), stepOf(viewModel), "$refusal")
      assertTrue(viewModel.pending.value.isEmpty())
      viewModel.dismissResult()
      runCurrent()
    }
  }

  @Test
  fun `a transition that failed leaves the flow idle for the host's retry`() = runTest {
    // A null argument would pick the parent-job overload and never complete.
    gateway.eraseResult = CompletableDeferred<ErasureOutcome?>().apply { complete(null) }
    val viewModel = viewModel()
    openConfirmation(viewModel)

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(1, gateway.eraseCalls)
  }

  @Test
  fun `the confirmation names the linked account's email`() = runTest {
    val viewModel = viewModel()

    viewModel.start()
    assertEquals("a@example.com", assertIs<ErasureStep.Explain>(stepOf(viewModel)).email)

    gateway.email = null
    viewModel.cancel()
    viewModel.start()
    assertNull(assertIs<ErasureStep.Explain>(stepOf(viewModel)).email)
  }

  @Test
  fun `a host retry that completes the erasure shows the completion message`() = runTest {
    gateway.eraseResult = CompletableDeferred<ErasureOutcome?>().apply { complete(null) }
    gateway.markedOwners.value = listOf(A_DATASET)
    val viewModel = viewModel()
    openConfirmation(viewModel)
    viewModel.confirm()
    assertEquals(ErasureStep.Idle, stepOf(viewModel))

    gateway.transition.value = TransitionState.Failed(TransitionKind.EraseGoogleAccount) {}
    gateway.transition.value = TransitionState.Working(TransitionKind.EraseGoogleAccount)
    runCurrent()
    gateway.markedOwners.value = emptyList()
    gateway.linkedSubject.value = null
    gateway.transition.value = TransitionState.Idle(null)

    assertEquals(ErasureStep.Done(ErasureMessage.Erased), stepOf(viewModel))
  }

  @Test
  fun `a host retry that leaves the account signed in or marked says nothing`() = runTest {
    gateway.eraseResult = CompletableDeferred<ErasureOutcome?>().apply { complete(null) }
    val viewModel = viewModel()
    openConfirmation(viewModel)
    viewModel.confirm()

    gateway.transition.value = TransitionState.Working(TransitionKind.EraseGoogleAccount)
    runCurrent()
    gateway.transition.value = TransitionState.Idle(null)

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `an unrelated sign-out after a failed run is not reported as an erasure`() = runTest {
    gateway.eraseResult = CompletableDeferred<ErasureOutcome?>().apply { complete(null) }
    val viewModel = viewModel()
    openConfirmation(viewModel)
    viewModel.confirm()

    gateway.transition.value = TransitionState.Working(TransitionKind.SignOut)
    runCurrent()
    gateway.linkedSubject.value = null
    gateway.transition.value = TransitionState.Idle(null)

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `an incomplete erasure leaves the flow idle and shows the pending sheet`() = runTest {
    gateway.eraseResult =
        CompletableDeferred(ErasureOutcome.Incomplete(DriveErasureReason.StillListed))
    val viewModel = viewModel()
    openConfirmation(viewModel)

    viewModel.confirm()
    gateway.markedOwners.value = listOf(A_DATASET)

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    val sheet = assertNotNull(viewModel.uiState.value.pendingSheet)
    assertEquals(A_DATASET, sheet.entry.owner)
    assertTrue(sheet.entry.ownerSignedIn)
    assertNull(sheet.problem)
  }

  @Test
  fun `every outcome and refusal has a typed message`() {
    assertEquals(ErasureMessage.Erased, ErasureOutcome.Erased.message())
    assertNull(ErasureOutcome.Incomplete(DriveErasureReason.Offline).message())
    val refusals =
        listOf(
            ErasureRefusal.NoRetained,
            ErasureRefusal.NotSignedInAsOwner,
            ErasureRefusal.Offline,
            ErasureRefusal.LocalStorage,
            ErasureRefusal.DriveUnavailable(GoogleAccessError.PermissionDenied),
        )
    refusals.forEach { assertNotNull(ErasureOutcome.Refused(it).message(), "$it") }
    assertEquals(
        ErasureMessage.DriveAccess(GoogleAccessError.PermissionDenied),
        ErasureRefusal.DriveUnavailable(GoogleAccessError.PermissionDenied).message(),
    )
  }
}
