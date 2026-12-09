package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureUiState
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingSheet
import org.jetbrains.compose.resources.StringResource

/** The window that draws the one snackbar at a time, so a message is never drawn twice. */
internal enum class SnackbarLayer {
  FinalDialog,
  ExplainSheet,
  PendingSheet,
  CompletionSheet,
  Screen,
}

/**
 * What the erasure shows now. The owner's authentication runs under the surface that asked for it
 * (the final question or the pending sheet), which stays up and shows its action as busy; every
 * other step is read from the state alone.
 */
internal data class ErasureSurfaces(
    val explain: ErasureStep.Explain? = null,
    val asksFinal: Boolean = false,
    val pending: PendingSheet? = null,
    val completed: Boolean = false,
    val busy: Boolean = false,
) {
  val snackbarLayer: SnackbarLayer
    get() =
        when {
          asksFinal -> SnackbarLayer.FinalDialog
          explain != null -> SnackbarLayer.ExplainSheet
          pending != null -> SnackbarLayer.PendingSheet
          completed -> SnackbarLayer.CompletionSheet
          else -> SnackbarLayer.Screen
        }

  fun next(state: ErasureUiState): ErasureSurfaces =
      when (val step = state.step) {
        is ErasureStep.Explain -> ErasureSurfaces(explain = step)
        is ErasureStep.ConfirmFinal -> ErasureSurfaces(explain = step.explain, asksFinal = true)
        ErasureStep.Authenticating -> copy(busy = true)
        // The host's blocking progress takes over, so nothing of the flow stays on screen.
        ErasureStep.Running -> ErasureSurfaces()
        is ErasureStep.Done -> ErasureSurfaces(completed = step.message == ErasureMessage.Erased)
        ErasureStep.Idle -> ErasureSurfaces(pending = state.pendingSheet)
      }
}

/** The text of the snackbar the state calls for; `null` when it calls for none. */
internal fun ErasureUiState.notice(): StringResource? =
    when (val step = step) {
      is ErasureStep.Explain -> step.problem?.copy()
      is ErasureStep.Done -> step.message.copy()
      ErasureStep.Idle -> pendingSheet?.problem?.copy()
      else -> null
    }
