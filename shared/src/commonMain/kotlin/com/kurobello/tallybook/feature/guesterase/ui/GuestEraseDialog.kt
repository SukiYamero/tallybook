package com.kurobello.tallybook.feature.guesterase.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookScreenSnackbar
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseActions
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseEffect
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseEntry
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseUiState
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseViewModel
import com.kurobello.tallybook.feature.guesterase.viewmodel.NoGuestErase
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.erasure_guest_failed
import tallybook.shared.generated.resources.profile_guest_erase_body
import tallybook.shared.generated.resources.profile_guest_erase_confirm
import tallybook.shared.generated.resources.profile_guest_erase_title

/**
 * The app-level entry for screens inside a dataset session (Profile): the confirmation outlives the
 * session that opens it, so it is handed down instead of being resolved again.
 */
internal val LocalGuestEraseEntry = staticCompositionLocalOf<GuestEraseEntry> { NoGuestErase }

/** Hosts the confirmation in the window; a failure shows its message above the dialog. */
@Composable
internal fun GuestEraseDialogHost(viewModel: GuestEraseViewModel) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  var message by remember { mutableStateOf<TallybookSnackbarMessage?>(null) }
  var nextToken by remember { mutableLongStateOf(0L) }
  LaunchedEffect(viewModel) {
    viewModel.effects.collect { effect ->
      when (effect) {
        GuestEraseEffect.Failed ->
            message =
                TallybookSnackbarMessage(
                    token = ++nextToken,
                    revision = 0,
                    message = getString(Res.string.erasure_guest_failed),
                    duration = TallybookSnackbarDuration.Long,
                    status = TallybookSnackbarStatus.Error,
                )
      }
    }
  }
  GuestEraseDialog(
      state = state,
      actions = viewModel,
      message = message,
      onMessageDismissed = { token -> if (message?.token == token) message = null },
  )
}

@Composable
internal fun GuestEraseDialog(
    state: GuestEraseUiState,
    actions: GuestEraseActions,
    message: TallybookSnackbarMessage?,
    onMessageDismissed: (Long) -> Unit,
) {
  TallybookConfirmationDialog(
      visible = state.isConfirming,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.profile_guest_erase_title),
              message = stringResource(Res.string.profile_guest_erase_body),
              confirmLabel = stringResource(Res.string.profile_guest_erase_confirm),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::onConfirm,
      onDismiss = actions::onDismiss,
      confirmColors = TallybookButtonDefaults.destructiveColors(),
      busy = state.isErasing,
      // A screen-level snackbar sits under the dialog window; this one is drawn inside it.
      overlay = {
        TallybookScreenSnackbar(message = message, isActive = true, onDismiss = onMessageDismissed)
      },
  )
}
