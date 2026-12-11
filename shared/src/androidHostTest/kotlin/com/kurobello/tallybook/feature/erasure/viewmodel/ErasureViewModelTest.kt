package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ErasureViewModelTest {
  private val gateway = FakeErasureGateway()
  private val effects = mutableListOf<ErasureEffect>()

  private fun TestScope.viewModel() =
      ErasureViewModel(gateway, backgroundScope).also {
        backgroundScope.launch { it.effects.collect { effect -> effects += effect } }
        runCurrent()
      }

  private fun TestScope.stepOf(viewModel: ErasureViewModel): ErasureStep {
    runCurrent()
    return viewModel.step.value
  }

  private fun TestScope.openFinal(viewModel: ErasureViewModel) {
    viewModel.start()
    runCurrent()
    viewModel.continueToFinal()
    runCurrent()
  }

  @Test
  fun `the entry is an action only while the network is up`() = runTest {
    val viewModel = viewModel()
    assertTrue(viewModel.available.value)

    gateway.network.value = false
    runCurrent()
    assertFalse(viewModel.available.value)

    viewModel.start()
    runCurrent()
    assertEquals(ErasureStep.Idle, viewModel.step.value)
    assertEquals(0, gateway.preflightCalls)

    gateway.network.value = true
    runCurrent()
    assertTrue(viewModel.available.value)
  }

  @Test
  fun `the entry is offered only while the linked account has a record`() = runTest {
    val viewModel = viewModel()
    assertTrue(viewModel.offered.value)

    gateway.linkedOwner.value = null
    runCurrent()
    assertFalse(viewModel.offered.value)

    gateway.linkedOwner.value = B_DATASET
    runCurrent()
    assertTrue(viewModel.offered.value)
  }

  @Test
  fun `a link that ends closes the first question with no message`() = runTest {
    val viewModel = viewModel()
    viewModel.start()
    assertEquals(ErasureStep.ConfirmFirst(A_DATASET), stepOf(viewModel))

    gateway.linkedOwner.value = null

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertTrue(effects.isEmpty())
  }

  @Test
  fun `another linked account closes the final question with no message`() = runTest {
    val viewModel = viewModel()
    openFinal(viewModel)
    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))

    gateway.linkedOwner.value = B_DATASET

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertTrue(effects.isEmpty())
  }

  @Test
  fun `the same owner arriving again keeps the question and the work is never closed`() = runTest {
    gateway.eraseResult = CompletableDeferred()
    val viewModel = viewModel()
    openFinal(viewModel)

    gateway.linkedOwner.value = A_DATASET
    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))

    viewModel.confirm()
    assertEquals(ErasureStep.Running, stepOf(viewModel))
    gateway.linkedOwner.value = null

    assertEquals(ErasureStep.Running, stepOf(viewModel))
    gateway.eraseResult.complete(ErasureOutcome.Erased)
    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `an authentication that fails after the account changed does not bring the question back`() =
      runTest {
        val reauth = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
        gateway.reauthResult = { reauth.await() }
        val viewModel = viewModel()
        openFinal(viewModel)
        viewModel.confirm()
        assertEquals(ErasureStep.Authenticating, stepOf(viewModel))

        gateway.linkedOwner.value = null
        runCurrent()
        reauth.complete(GoogleAccessResult.Failure(GoogleAccessError.Network))

        assertEquals(ErasureStep.Idle, stepOf(viewModel))
      }

  @Test
  fun `start asks the first question for the account of the preflight and erases nothing`() =
      runTest {
        val viewModel = viewModel()

        viewModel.start()

        assertEquals(ErasureStep.ConfirmFirst(A_DATASET), stepOf(viewModel))
        assertEquals(0, gateway.eraseCalls)
        assertEquals(0, gateway.reauthOwners.size)
        assertTrue(effects.isEmpty())
      }

  @Test
  fun `a preflight that cannot continue opens no dialog and says why`() = runTest {
    val reasons =
        mapOf(
            ErasePreflight.NotSignedInAsOwner to ErasureMessage.NotSignedInAsOwner,
            ErasePreflight.NoRetained to ErasureMessage.NoRetained,
            ErasePreflight.LocalStorage to ErasureMessage.CouldNotStart,
        )
    val viewModel = viewModel()
    for ((preflight, message) in reasons) {
      gateway.preflightResult = { preflight }
      effects.clear()

      viewModel.start()

      assertEquals(ErasureStep.Idle, stepOf(viewModel), "$preflight")
      assertEquals(listOf<ErasureEffect>(ErasureEffect.Refused(message)), effects, "$preflight")
    }
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a reaction that is erasing the account opens no dialog and shows nothing`() = runTest {
    gateway.preflightResult = { ErasePreflight.ErasedElsewhere }
    val viewModel = viewModel()

    viewModel.start()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertTrue(effects.isEmpty(), "$effects")
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `cancelling either question closes the flow and calls nothing`() = runTest {
    val viewModel = viewModel()
    viewModel.start()
    assertEquals(ErasureStep.ConfirmFirst(A_DATASET), stepOf(viewModel))

    viewModel.cancel()
    assertEquals(ErasureStep.Idle, stepOf(viewModel))

    openFinal(viewModel)
    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))
    viewModel.cancel()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(0, gateway.reauthOwners.size)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `confirming authenticates the owner, erases once and leaves nothing to show`() = runTest {
    val viewModel = viewModel()
    openFinal(viewModel)

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(listOf(A_DATASET), gateway.reauthOwners)
    assertEquals(1, gateway.eraseCalls)
    assertTrue(effects.isEmpty())
  }

  @Test
  fun `a connection lost before the final tap refuses without authenticating and keeps the question`() =
      runTest {
        val viewModel = viewModel()
        openFinal(viewModel)
        val preflightsBefore = gateway.preflightCalls
        gateway.network.value = false
        runCurrent()

        viewModel.confirm()

        assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))
        assertEquals(
            listOf<ErasureEffect>(ErasureEffect.Refused(ErasureMessage.Offline)),
            effects,
        )
        assertTrue(gateway.reauthOwners.isEmpty())
        assertEquals(0, gateway.eraseCalls)
        assertEquals(preflightsBefore, gateway.preflightCalls)
      }

  @Test
  fun `the final tap works from the same question once the connection is back`() = runTest {
    val viewModel = viewModel()
    openFinal(viewModel)
    gateway.network.value = false
    runCurrent()
    viewModel.confirm()
    runCurrent()
    gateway.network.value = true
    runCurrent()

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(listOf(A_DATASET), gateway.reauthOwners)
    assertEquals(1, gateway.eraseCalls)
    assertEquals(
        listOf<ErasureEffect>(ErasureEffect.Refused(ErasureMessage.Offline)),
        effects,
    )
  }

  @Test
  fun `an offline final tap repeated refuses each time and never authenticates or erases`() =
      runTest {
        val viewModel = viewModel()
        openFinal(viewModel)
        gateway.network.value = false
        runCurrent()

        viewModel.confirm()
        viewModel.confirm()
        runCurrent()

        assertEquals(ErasureStep.ConfirmFinal(A_DATASET), viewModel.step.value)
        assertEquals(
            List<ErasureEffect>(2) { ErasureEffect.Refused(ErasureMessage.Offline) },
            effects,
        )
        assertTrue(gateway.reauthOwners.isEmpty())
        assertEquals(0, gateway.eraseCalls)
      }

  @Test
  fun `a connection lost before continuing still opens the final question`() = runTest {
    val viewModel = viewModel()
    viewModel.start()
    runCurrent()
    gateway.network.value = false
    runCurrent()

    viewModel.continueToFinal()

    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))
    assertTrue(effects.isEmpty())
    assertTrue(gateway.reauthOwners.isEmpty())
  }

  @Test
  fun `the final question stays up and busy through authenticating and running`() = runTest {
    val reauth = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    gateway.reauthResult = { reauth.await() }
    gateway.eraseResult = CompletableDeferred()
    val viewModel = viewModel()
    openFinal(viewModel)

    viewModel.confirm()
    val authenticating = stepOf(viewModel)
    assertEquals(ErasureStep.Authenticating, authenticating)
    assertTrue(authenticating.asksFinal && authenticating.isBusy)
    assertEquals(0, gateway.eraseCalls)

    reauth.complete(GoogleAccessResult.Success(ACCOUNT_A))
    val running = stepOf(viewModel)
    assertEquals(ErasureStep.Running, running)
    assertTrue(running.asksFinal && running.isBusy)
    assertEquals(1, gateway.eraseCalls)

    viewModel.cancel()
    assertEquals(ErasureStep.Running, stepOf(viewModel))

    gateway.eraseResult.complete(ErasureOutcome.Erased)
    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }

  @Test
  fun `a cancelled authentication returns to the final question and erases nothing`() = runTest {
    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.Cancelled) }
    val viewModel = viewModel()
    openFinal(viewModel)

    viewModel.confirm()

    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))
    assertEquals(0, gateway.eraseCalls)
    assertTrue(effects.isEmpty())
  }

  @Test
  fun `the wrong account is refused and nothing is erased`() = runTest {
    gateway.reauthResult = { GoogleAccessResult.Failure(GoogleAccessError.IdentityMismatch) }
    val viewModel = viewModel()
    openFinal(viewModel)

    viewModel.confirm()

    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel))
    assertEquals(listOf<ErasureEffect>(ErasureEffect.Problem(ErasureProblem.WrongAccount)), effects)
    assertEquals(0, gateway.eraseCalls)
    assertEquals(1, gateway.preflightCalls)
  }

  @Test
  fun `an unfinished check or a network failure keeps the final question and never reads as the wrong account`() =
      runTest {
        val viewModel = viewModel()
        openFinal(viewModel)
        for (error in listOf(GoogleAccessError.CleanupPending, GoogleAccessError.Network)) {
          effects.clear()
          gateway.reauthResult = { GoogleAccessResult.Failure(error) }

          viewModel.confirm()

          assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel), "$error")
          assertEquals(
              listOf<ErasureEffect>(ErasureEffect.Problem(ErasureProblem.Access(error))),
              effects,
              "$error",
          )
        }
        assertEquals(0, gateway.eraseCalls)

        gateway.reauthResult = { GoogleAccessResult.Success(ACCOUNT_A) }
        viewModel.confirm()
        assertEquals(ErasureStep.Idle, stepOf(viewModel))
        assertEquals(1, gateway.eraseCalls)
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
    val viewModel = viewModel()
    openFinal(viewModel)
    for (error in others) {
      effects.clear()
      gateway.reauthResult = { GoogleAccessResult.Failure(error) }

      viewModel.confirm()

      assertEquals(ErasureStep.ConfirmFinal(A_DATASET), stepOf(viewModel), "$error")
      assertEquals(
          listOf<ErasureEffect>(ErasureEffect.Problem(ErasureProblem.Access(error))),
          effects,
          "$error",
      )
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
  fun `an account that changed since the confirmation erases nothing and says so`() = runTest {
    val viewModel = viewModel()
    openFinal(viewModel)
    gateway.preflightResult = { ErasePreflight.Ready(B_DATASET) }

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(
        listOf<ErasureEffect>(ErasureEffect.Refused(ErasureMessage.NotSignedInAsOwner)),
        effects,
    )
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a reaction that began after the confirmation erases nothing and shows nothing`() = runTest {
    val viewModel = viewModel()
    openFinal(viewModel)
    gateway.preflightResult = { ErasePreflight.ErasedElsewhere }

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertTrue(effects.isEmpty(), "$effects")
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a refusal because a reaction holds the account shows nothing`() = runTest {
    gateway.eraseResult =
        CompletableDeferred(ErasureOutcome.Refused(ErasureRefusal.ErasedElsewhere))
    val viewModel = viewModel()
    openFinal(viewModel)

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertTrue(effects.isEmpty(), "$effects")
  }

  @Test
  fun `a preflight that turned unreadable after authentication erases nothing`() = runTest {
    val viewModel = viewModel()
    openFinal(viewModel)
    gateway.preflightResult = { ErasePreflight.LocalStorage }

    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(
        listOf<ErasureEffect>(ErasureEffect.Refused(ErasureMessage.CouldNotStart)),
        effects,
    )
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a refused erasure closes the flow with its matching message`() = runTest {
    val refusals =
        mapOf<ErasureRefusal, ErasureMessage>(
            ErasureRefusal.LocalStorage to ErasureMessage.CouldNotStart,
            ErasureRefusal.NoRetained to ErasureMessage.CouldNotStart,
            ErasureRefusal.TooManyDatasets to ErasureMessage.CouldNotStart,
            ErasureRefusal.Offline to ErasureMessage.Offline,
            ErasureRefusal.NotSignedInAsOwner to ErasureMessage.NotSignedInAsOwner,
            ErasureRefusal.DriveUnavailable(GoogleAccessError.ConsentRequired) to
                ErasureMessage.DriveAccess(GoogleAccessError.ConsentRequired),
        )
    for ((refusal, message) in refusals) {
      effects.clear()
      gateway.eraseResult = CompletableDeferred(ErasureOutcome.Refused(refusal))
      val viewModel = viewModel()
      openFinal(viewModel)

      viewModel.confirm()

      assertEquals(ErasureStep.Idle, stepOf(viewModel), "$refusal")
      assertEquals(listOf<ErasureEffect>(ErasureEffect.Refused(message)), effects, "$refusal")
    }
  }

  @Test
  fun `an erasure that completed or was interrupted shows nothing`() = runTest {
    val outcomes =
        listOf(ErasureOutcome.Erased) + DriveErasureReason.entries.map(ErasureOutcome::Incomplete)
    for (outcome in outcomes) {
      gateway.eraseResult = CompletableDeferred(outcome)
      val viewModel = viewModel()
      openFinal(viewModel)

      viewModel.confirm()

      assertEquals(ErasureStep.Idle, stepOf(viewModel), "$outcome")
    }
    assertTrue(effects.isEmpty())
  }

  @Test
  fun `a first run that failed asks the final question again and a second tap erases`() = runTest {
    // A null argument would pick the parent-job overload and never complete.
    gateway.eraseResult = CompletableDeferred<ErasureOutcome?>().apply { complete(null) }
    val viewModel = viewModel()
    openFinal(viewModel)

    viewModel.confirm()

    val step = stepOf(viewModel)
    assertEquals(ErasureStep.ConfirmFinal(A_DATASET), step)
    assertFalse(step.isBusy)
    assertEquals(listOf<ErasureEffect>(ErasureEffect.EraseFailed), effects)

    gateway.eraseResult = CompletableDeferred(ErasureOutcome.Erased)
    viewModel.confirm()

    assertEquals(ErasureStep.Idle, stepOf(viewModel))
    assertEquals(2, gateway.eraseCalls)
    assertEquals(listOf<ErasureEffect>(ErasureEffect.EraseFailed), effects)
  }

  @Test
  fun `a first run that failed after the marker was written closes the dialogs and says nothing`() =
      runTest {
        gateway.eraseResult = CompletableDeferred<ErasureOutcome?>().apply { complete(null) }
        gateway.preflightResult = {
          ErasePreflight.Ready(A_DATASET, marked = gateway.eraseCalls > 0)
        }
        val viewModel = viewModel()
        openFinal(viewModel)

        viewModel.confirm()

        assertEquals(ErasureStep.Idle, stepOf(viewModel))
        assertTrue(effects.isEmpty(), "$effects")
        assertEquals(1, gateway.eraseCalls)
      }

  @Test
  fun `the failure of the automatic resume is announced and its retry runs the resume`() = runTest {
    val viewModel = viewModel()

    gateway.resumeFailureSignals.tryEmit(Unit)
    runCurrent()
    assertEquals(listOf<ErasureEffect>(ErasureEffect.ResumeFailed), effects)
    assertEquals(0, gateway.resumeRetries)

    viewModel.retryResume()
    assertEquals(1, gateway.resumeRetries)
    assertEquals(0, gateway.eraseCalls)
    assertEquals(ErasureStep.Idle, stepOf(viewModel))
  }
}
