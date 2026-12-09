package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.ui.component.LastWhileVisible
import com.kurobello.tallybook.core.ui.component.ModalBottomSheetCallbacks
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookModalBottomSheet
import com.kurobello.tallybook.core.ui.component.TallybookScreenSnackbar
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureEntry
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureUiState
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.NoErasure
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingSheet
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.erasure_done_title
import tallybook.shared.generated.resources.erasure_explain_title
import tallybook.shared.generated.resources.erasure_final_confirm
import tallybook.shared.generated.resources.erasure_final_guest_data
import tallybook.shared.generated.resources.erasure_final_message
import tallybook.shared.generated.resources.erasure_pending_title

/** Where Google lists the apps that hold a permission on the account, to remove Tallybook's. */
internal const val GOOGLE_PERMISSIONS_URL = "https://myaccount.google.com/connections"

/**
 * The app-level entry for screens inside a dataset session (Profile): the flow outlives the session
 * its erasure closes, so it is handed down instead of being resolved again.
 */
internal val LocalErasureEntry = staticCompositionLocalOf<ErasureEntry> { NoErasure }

/**
 * Draws the Google erasure outside the dataset session, which the erasure closes: the confirmation,
 * the final question, the completion message and the unfinished-erasure sheet. The progress and the
 * failure of the work itself belong to the transition host.
 */
@Composable
internal fun ErasureSheetHost(viewModel: ErasureViewModel) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val uriHandler = LocalUriHandler.current
  ErasureSheetHost(
      state = state,
      actions = viewModel,
      onOpenPermissions = { uriHandler.openIfPossible(GOOGLE_PERMISSIONS_URL) },
  )
}

// A phone with no app that opens the link throws; the completion message already says where it is.
private fun UriHandler.openIfPossible(uri: String) {
  try {
    openUri(uri)
  } catch (_: IllegalArgumentException) {}
}

@Composable
internal fun ErasureSheetHost(
    state: ErasureUiState,
    actions: ErasureActions,
    onOpenPermissions: () -> Unit,
) {
  var held by remember { mutableStateOf(ErasureSurfaces()) }
  val surfaces = held.next(state)
  SideEffect { if (held != surfaces) held = surfaces }
  val snackbar = rememberErasureSnackbar(state, actions)
  val currentSurfaces by rememberUpdatedState(surfaces)
  val explain = remember { LastWhileVisible<ErasureStep.Explain?>(null) }
  val pending = remember { LastWhileVisible<PendingSheet?>(null) }

  ExplainSheet(
      visible = surfaces.explain != null,
      explain = explain.resolve(surfaces.explain != null, surfaces.explain),
      actions = actions,
      canDismiss = { currentSurfaces.explain != null && !currentSurfaces.asksFinal },
      overlay = { snackbar.LayerOverlay(SnackbarLayer.ExplainSheet, surfaces) },
  )
  FinalDialog(
      surfaces = surfaces,
      explain = explain.resolve(surfaces.explain != null, surfaces.explain),
      actions = actions,
      overlay = { snackbar.LayerOverlay(SnackbarLayer.FinalDialog, surfaces) },
  )
  val shownPending = surfaces.pending
  TallybookModalBottomSheet(
      visible = shownPending != null,
      paneTitle = stringResource(Res.string.erasure_pending_title),
      callbacks =
          ModalBottomSheetCallbacks(
              onDismiss = actions::notNow,
              onDismissRequest = {
                val allowed = !currentSurfaces.busy
                if (allowed) actions.notNow()
                allowed
              },
          ),
      overlay = { snackbar.LayerOverlay(SnackbarLayer.PendingSheet, surfaces) },
  ) {
    pending.resolve(shownPending != null, shownPending)?.let {
      PendingSheetContent(entry = it.entry, busy = surfaces.busy, actions = actions)
    }
  }
  TallybookModalBottomSheet(
      visible = surfaces.completed,
      paneTitle = stringResource(Res.string.erasure_done_title),
      onDismiss = actions::dismissResult,
      overlay = { snackbar.LayerOverlay(SnackbarLayer.CompletionSheet, surfaces) },
  ) {
    CompletionSheetContent(onOpenPermissions = onOpenPermissions, onClose = actions::dismissResult)
  }
  Box(modifier = Modifier.fillMaxSize()) { snackbar.LayerOverlay(SnackbarLayer.Screen, surfaces) }
}

@Composable
private fun ExplainSheet(
    visible: Boolean,
    explain: ErasureStep.Explain?,
    actions: ErasureActions,
    canDismiss: () -> Boolean,
    overlay: @Composable BoxScope.() -> Unit,
) {
  TallybookModalBottomSheet(
      visible = visible,
      paneTitle = stringResource(Res.string.erasure_explain_title),
      callbacks =
          ModalBottomSheetCallbacks(
              onDismiss = actions::cancel,
              onDismissRequest = {
                val allowed = canDismiss()
                if (allowed) actions.cancel()
                allowed
              },
          ),
      overlay = overlay,
  ) {
    if (explain != null) ExplainSheetContent(explain = explain, actions = actions)
  }
}

@Composable
private fun FinalDialog(
    surfaces: ErasureSurfaces,
    explain: ErasureStep.Explain?,
    actions: ErasureActions,
    overlay: @Composable BoxScope.() -> Unit,
) {
  val guestData =
      if (explain?.erasesGuestCopy == true) {
        " " + stringResource(Res.string.erasure_final_guest_data)
      } else {
        ""
      }
  TallybookConfirmationDialog(
      visible = surfaces.asksFinal,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.erasure_explain_title),
              message = stringResource(Res.string.erasure_final_message) + guestData,
              confirmLabel = stringResource(Res.string.erasure_final_confirm),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::confirm,
      onDismiss = actions::cancel,
      confirmColors = TallybookButtonDefaults.destructiveColors(),
      busy = surfaces.busy,
      overlay = overlay,
  )
}

/** The snackbar the flow shows for a problem or a refusal, and the layer that is to draw it. */
private class ErasureSnackbar(
    private val message: TallybookSnackbarMessage?,
    private val onDismissed: (Long) -> Unit,
) {
  @Composable
  fun LayerOverlay(layer: SnackbarLayer, surfaces: ErasureSurfaces) {
    if (surfaces.snackbarLayer == layer) {
      TallybookScreenSnackbar(message = message, isActive = true, onDismiss = onDismissed)
    }
  }
}

@Composable
private fun rememberErasureSnackbar(
    state: ErasureUiState,
    actions: ErasureActions,
): ErasureSnackbar {
  var message by remember { mutableStateOf<TallybookSnackbarMessage?>(null) }
  var nextToken by remember { mutableLongStateOf(0L) }
  val notice = state.notice()
  val refused = (state.step as? ErasureStep.Done)?.message?.takeIf { it != ErasureMessage.Erased }
  LaunchedEffect(notice) {
    if (notice == null) return@LaunchedEffect
    message =
        TallybookSnackbarMessage(
            token = ++nextToken,
            revision = 0,
            message = getString(notice),
            duration = TallybookSnackbarDuration.Long,
            status = TallybookSnackbarStatus.Error,
        )
    // A refusal is read once: it has no screen to stay on, and a later flow starts clean.
    if (refused != null) actions.dismissResult()
  }
  return remember(message) {
    ErasureSnackbar(message) { token -> if (message?.token == token) message = null }
  }
}
