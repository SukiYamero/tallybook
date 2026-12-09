package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureBlock
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureProblem
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureUiState
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingErase
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingSheet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_explain_guest_copy
import tallybook.shared.generated.resources.erasure_explain_guest_copy_diverged
import tallybook.shared.generated.resources.erasure_explain_guest_copy_unknown
import tallybook.shared.generated.resources.erasure_explain_protected
import tallybook.shared.generated.resources.erasure_message_could_not_start
import tallybook.shared.generated.resources.erasure_problem_cleanup_pending
import tallybook.shared.generated.resources.erasure_problem_wrong_account

private val FACTS_NONE =
    RetainedFacts(hasProtectedCopy = false, guestCopy = GuestCopyState.NotPending)
private val OWN = PendingErase(A_DATASET, ownerSignedIn = true, isActiveSelection = true)
private val SHEET = PendingSheet(OWN, problem = null)
private val EXPLAIN =
    ErasureStep.Explain(A_DATASET, FACTS_NONE, block = null, email = "a@example.com")

class ErasureUiLogicTest {
  @Test
  fun `the confirmation shows exactly the lines the facts flag`() {
    assertEquals(emptyList(), null.factLines())
    assertEquals(emptyList(), FACTS_NONE.factLines())
    assertEquals(
        listOf(Res.string.erasure_explain_protected),
        FACTS_NONE.copy(hasProtectedCopy = true).factLines(),
    )
    assertEquals(
        listOf(Res.string.erasure_explain_guest_copy),
        FACTS_NONE.copy(guestCopy = GuestCopyState.Moved).factLines(),
    )
    assertEquals(
        listOf(
            Res.string.erasure_explain_protected,
            Res.string.erasure_explain_guest_copy_diverged,
        ),
        RetainedFacts(true, GuestCopyState.Diverged).factLines(),
    )
    assertEquals(
        listOf(Res.string.erasure_explain_guest_copy_unknown),
        FACTS_NONE.copy(guestCopy = GuestCopyState.Unknown).factLines(),
    )
  }

  @Test
  fun `every guest copy state and every block has a line`() {
    GuestCopyState.entries.forEach { assertEquals(true, it in guestCopyLines, "$it") }
    ErasureBlock.entries.forEach { assertEquals(true, it in blockCopy, "$it") }
  }

  @Test
  fun `the final question keeps the explanation, and authenticating keeps what asked for it`() {
    val asking = ErasureSurfaces().next(ErasureUiState(ErasureStep.ConfirmFinal(EXPLAIN)))
    assertEquals(ErasureSurfaces(explain = EXPLAIN, asksFinal = true), asking)

    val authenticating = asking.next(ErasureUiState(ErasureStep.Authenticating))
    assertEquals(asking.copy(busy = true), authenticating)

    val failed =
        authenticating.next(ErasureUiState(EXPLAIN.copy(problem = ErasureProblem.WrongAccount)))
    assertEquals(
        ErasureSurfaces(explain = EXPLAIN.copy(problem = ErasureProblem.WrongAccount)),
        failed,
    )
  }

  @Test
  fun `the pending sheet stays up and busy while its retry authenticates`() {
    val shown = ErasureSurfaces().next(ErasureUiState(ErasureStep.Idle, SHEET))
    assertEquals(ErasureSurfaces(pending = SHEET), shown)

    val authenticating = shown.next(ErasureUiState(ErasureStep.Authenticating, null))
    assertEquals(ErasureSurfaces(pending = SHEET, busy = true), authenticating)

    assertEquals(ErasureSurfaces(), authenticating.next(ErasureUiState(ErasureStep.Running)))
    assertEquals(
        ErasureSurfaces(pending = SHEET),
        authenticating.next(ErasureUiState(ErasureStep.Idle, SHEET)),
    )
  }

  @Test
  fun `running shows nothing of the flow and only the completion keeps a surface`() {
    val running =
        ErasureSurfaces(explain = EXPLAIN, asksFinal = true, busy = true)
            .next(ErasureUiState(ErasureStep.Running))
    assertEquals(ErasureSurfaces(), running)

    assertEquals(
        ErasureSurfaces(completed = true),
        running.next(ErasureUiState(ErasureStep.Done(ErasureMessage.Erased))),
    )
    assertEquals(
        ErasureSurfaces(),
        running.next(ErasureUiState(ErasureStep.Done(ErasureMessage.CouldNotStart))),
    )
  }

  @Test
  fun `a message is drawn by the top window only`() {
    assertEquals(
        SnackbarLayer.FinalDialog,
        ErasureSurfaces(explain = EXPLAIN, asksFinal = true).snackbarLayer,
    )
    assertEquals(SnackbarLayer.ExplainSheet, ErasureSurfaces(explain = EXPLAIN).snackbarLayer)
    assertEquals(SnackbarLayer.PendingSheet, ErasureSurfaces(pending = SHEET).snackbarLayer)
    assertEquals(SnackbarLayer.CompletionSheet, ErasureSurfaces(completed = true).snackbarLayer)
    assertEquals(SnackbarLayer.Screen, ErasureSurfaces().snackbarLayer)
  }

  @Test
  fun `problems and refusals call for a snackbar and nothing else does`() {
    assertEquals(
        Res.string.erasure_problem_wrong_account,
        ErasureUiState(EXPLAIN.copy(problem = ErasureProblem.WrongAccount)).notice(),
    )
    assertEquals(
        Res.string.erasure_problem_cleanup_pending,
        ErasureUiState(
                EXPLAIN.copy(problem = ErasureProblem.Retryable(GoogleAccessError.CleanupPending))
            )
            .notice(),
    )
    assertEquals(
        Res.string.erasure_message_could_not_start,
        ErasureUiState(ErasureStep.Done(ErasureMessage.CouldNotStart)).notice(),
    )
    assertEquals(
        Res.string.erasure_problem_wrong_account,
        ErasureUiState(ErasureStep.Idle, PendingSheet(OWN, ErasureProblem.WrongAccount)).notice(),
    )
    assertNull(ErasureUiState(EXPLAIN).notice())
    assertNull(ErasureUiState(ErasureStep.Done(ErasureMessage.Erased)).notice())
    assertNull(ErasureUiState(ErasureStep.Idle, SHEET).notice())
    assertNull(ErasureUiState(ErasureStep.Running).notice())
    assertFalse(ErasureUiState(ErasureStep.Authenticating).notice() != null)
  }
}
