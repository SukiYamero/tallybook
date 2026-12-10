package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookScreenSnackbar
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureEffect
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureEntry
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.NoErasure
import com.kurobello.tallybook.feature.erasure.viewmodel.asksFinal
import com.kurobello.tallybook.feature.erasure.viewmodel.asksFirst
import com.kurobello.tallybook.feature.erasure.viewmodel.isBusy
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.erasure_confirm_body
import tallybook.shared.generated.resources.erasure_confirm_continue
import tallybook.shared.generated.resources.erasure_confirm_title
import tallybook.shared.generated.resources.erasure_final_confirm
import tallybook.shared.generated.resources.erasure_final_title
import tallybook.shared.generated.resources.retry

/**
 * The app-level entry for screens inside a dataset session (Profile): the flow outlives the session
 * its erasure closes, so it is handed down instead of being resolved again.
 */
internal val LocalErasureEntry = staticCompositionLocalOf<ErasureEntry> { NoErasure }

/**
 * Draws the Google erasure outside the dataset session, which the erasure closes: the two questions
 * and the snackbar of whatever went wrong. The progress of the work itself belongs to the
 * transition host.
 */
@Composable
internal fun ErasureDialogHost(viewModel: ErasureViewModel) {
  val step by viewModel.step.collectAsStateWithLifecycle()
  var message by remember { mutableStateOf<TallybookSnackbarMessage?>(null) }
  var nextToken by remember { mutableLongStateOf(0L) }
  var resumeFailureToken by remember { mutableStateOf<Long?>(null) }
  val offered by viewModel.offered.collectAsStateWithLifecycle()
  // The retry of a failure is meaningless once the erase it belongs to has completed.
  LaunchedEffect(offered) { if (!offered && message?.token == resumeFailureToken) message = null }
  LaunchedEffect(viewModel) {
    viewModel.effects.collect { effect ->
      if (effect == ErasureEffect.ResumeFailed) resumeFailureToken = nextToken + 1
      message =
          TallybookSnackbarMessage(
              token = ++nextToken,
              revision = 0,
              message = getString(effect.text()),
              duration = TallybookSnackbarDuration.Long,
              actionLabel =
                  if (effect == ErasureEffect.ResumeFailed) getString(Res.string.retry) else null,
              status = TallybookSnackbarStatus.Error,
          )
    }
  }
  ErasureDialogs(
      step = step,
      actions = viewModel,
      message = message,
      onMessageDismissed = { token -> if (message?.token == token) message = null },
      onMessageAction = { token ->
        if (message?.token == token) {
          message = null
          viewModel.retryResume()
        }
      },
  )
}

/**
 * The snackbar is drawn inside the dialog that is up, because a screen-level one sits under the
 * dialog window; with no dialog it is drawn on the screen.
 */
@Composable
internal fun ErasureDialogs(
    step: ErasureStep,
    actions: ErasureActions,
    message: TallybookSnackbarMessage?,
    onMessageDismissed: (Long) -> Unit,
    onMessageAction: (Long) -> Unit,
) {
  val snackbar: @Composable BoxScope.() -> Unit = {
    TallybookScreenSnackbar(
        message = message,
        isActive = true,
        onDismiss = onMessageDismissed,
        onAction = onMessageAction,
    )
  }
  TallybookConfirmationDialog(
      visible = step.asksFirst,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.erasure_confirm_title),
              message = stringResource(Res.string.erasure_confirm_body),
              confirmLabel = stringResource(Res.string.erasure_confirm_continue),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::continueToFinal,
      onDismiss = actions::cancel,
      overlay = snackbar,
  )
  TallybookConfirmationDialog(
      visible = step.asksFinal,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.erasure_final_title),
              confirmLabel = stringResource(Res.string.erasure_final_confirm),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::confirm,
      onDismiss = actions::cancel,
      confirmColors = TallybookButtonDefaults.destructiveColors(),
      busy = step.isBusy,
      overlay = snackbar,
  )
  if (!step.asksFirst && !step.asksFinal) {
    Box(modifier = Modifier.fillMaxSize()) { snackbar() }
  }
}
