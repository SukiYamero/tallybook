package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.ownsItsProgress
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookLoadingState
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.layout.TallybookScreenFrame
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.association_failed_body
import tallybook.shared.generated.resources.association_failed_create_title
import tallybook.shared.generated.resources.association_failed_move_title
import tallybook.shared.generated.resources.association_inspect_failed_body
import tallybook.shared.generated.resources.association_inspect_failed_title
import tallybook.shared.generated.resources.association_working_create
import tallybook.shared.generated.resources.association_working_merge
import tallybook.shared.generated.resources.association_working_move
import tallybook.shared.generated.resources.close
import tallybook.shared.generated.resources.dataset_failed_body
import tallybook.shared.generated.resources.dataset_failed_converge_title
import tallybook.shared.generated.resources.dataset_failed_join_title
import tallybook.shared.generated.resources.dataset_failed_sign_out_title
import tallybook.shared.generated.resources.dataset_failed_title
import tallybook.shared.generated.resources.dataset_failed_whole_copy_title
import tallybook.shared.generated.resources.dataset_guest_error_body
import tallybook.shared.generated.resources.dataset_guest_error_title
import tallybook.shared.generated.resources.dataset_store_error_body
import tallybook.shared.generated.resources.dataset_working_converge
import tallybook.shared.generated.resources.dataset_working_join
import tallybook.shared.generated.resources.dataset_working_sign_out
import tallybook.shared.generated.resources.dataset_working_switch
import tallybook.shared.generated.resources.dataset_working_whole_copy
import tallybook.shared.generated.resources.erasure_google_working
import tallybook.shared.generated.resources.loading
import tallybook.shared.generated.resources.retry
import tallybook.shared.generated.resources.startup_error_body
import tallybook.shared.generated.resources.startup_error_title
import tallybook.shared.generated.resources.sync_erase_failed_body
import tallybook.shared.generated.resources.sync_erase_failed_title
import tallybook.shared.generated.resources.sync_erase_working

/**
 * Renders what a dataset switch and the startup selection need above [content], which holds the
 * session shell: this host sits outside `key(sessionKey)`, so its progress and errors survive the
 * shell being replaced. A selection that only offers something (association or merge) draws nothing
 * here; the association sheet asks for it.
 */
@Composable
internal fun DatasetTransitionHost(
    state: TransitionState,
    onRetrySelection: () -> Unit,
    content: @Composable () -> Unit,
) {
  val blocking = state.showsBlockingScreen
  Box(modifier = Modifier.fillMaxSize()) {
    // Hidden, not removed, so the session shell keeps its state. `pointerInput` does not stop an
    // accessibility click, so the content must also leave the semantics tree. `canFocus` on this
    // wrapper would stop at scroll containers and focus groups, so focus is held by the blocking
    // screen instead; the key guard covers a content node that still has it for a frame.
    Box(
        modifier =
            Modifier.fillMaxSize()
                .then(if (blocking) HIDDEN_FROM_ACCESSIBILITY else Modifier)
                .onPreviewKeyEvent { blocking }
    ) {
      content()
    }
    if (blocking) ConsumeBack()
    when (state) {
      is TransitionState.Working ->
          if (!state.kind.ownsItsProgress) {
            BlockingScreen {
              // Nothing here is focusable, so the screen needs an anchor to hold focus.
              Box(modifier = Modifier.focusable()) {
                TallybookLoadingState(
                    contentDescription = stringResource(Res.string.loading),
                    supportingText = workingMessage(state.kind)?.let { stringResource(it) },
                )
              }
            }
          }
      is TransitionState.Failed -> {
        val title = failedTitle(state.kind)
        val body = failedBody(state.kind)
        if (title != null && body != null) {
          BlockingScreen {
            FailureMessage(
                title = stringResource(title),
                body = stringResource(body),
                onRetry = state.retry,
            )
          }
        }
      }
      is TransitionState.Idle ->
          when (val selection = state.selection) {
            is StartupSelection.GuestWithError -> GuestErrorDialog(selection, onRetrySelection)
            is StartupSelection.OpenGoogle,
            is StartupSelection.OpenGuest,
            is StartupSelection.ErasePending,
            is StartupSelection.FinishErasedElsewhere,
            null -> Unit
          }
    }
  }
}

/**
 * Swallows Back above every handler the content registers. The Compose `NavigationBackHandler`
 * ranks by registration order, so a content handler that composes while the screen is up would
 * outrank it; overlay priority does not depend on order.
 */
@Composable
private fun ConsumeBack() {
  // Previews and bare test hosts have no owner, so there is no Back to intercept.
  val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher ?: return
  DisposableEffect(dispatcher) {
    val handler =
        object :
            NavigationEventHandler<NavigationEventInfo>(
                initialInfo = NavigationEventInfo.None,
                isBackEnabled = true,
            ) {
          // `onBackCompleted` throws by default.
          override fun onBackCompleted() = Unit
        }
    dispatcher.addHandler(handler, NavigationEventDispatcher.PRIORITY_OVERLAY)
    onDispose { handler.remove() }
  }
}

private val HIDDEN_FROM_ACCESSIBILITY = Modifier.clearAndSetSemantics {}

private val TransitionState.showsBlockingScreen: Boolean
  get() =
      when (this) {
        is TransitionState.Working -> !kind.ownsItsProgress
        is TransitionState.Failed -> failedTitle(kind) != null && failedBody(kind) != null
        is TransitionState.Idle -> false
      }

// Startup and the account check show only the loading frame.
internal fun workingMessage(kind: TransitionKind): StringResource? =
    when (kind) {
      TransitionKind.Startup,
      TransitionKind.AssociationInspect -> null
      TransitionKind.Switch -> Res.string.dataset_working_switch
      TransitionKind.SignOut -> Res.string.dataset_working_sign_out
      TransitionKind.AssociationCreate -> Res.string.association_working_create
      TransitionKind.AssociationMove -> Res.string.association_working_move
      TransitionKind.AssociationMerge -> Res.string.association_working_merge
      TransitionKind.EraseGoogleData -> Res.string.sync_erase_working
      TransitionKind.AssociationJoin -> Res.string.dataset_working_join
      TransitionKind.Converge -> Res.string.dataset_working_converge
      TransitionKind.WholeCopyReplace -> Res.string.dataset_working_whole_copy
      TransitionKind.EraseGuest,
      TransitionKind.ErasedElsewhere -> null
      TransitionKind.EraseGoogleAccount -> Res.string.erasure_google_working
    }

// `null`: the caller of that kind shows its own failure.
internal fun failedTitle(kind: TransitionKind): StringResource? =
    when (kind) {
      TransitionKind.Startup -> Res.string.startup_error_title
      TransitionKind.Switch -> Res.string.dataset_failed_title
      TransitionKind.SignOut -> Res.string.dataset_failed_sign_out_title
      TransitionKind.AssociationInspect -> Res.string.association_inspect_failed_title
      TransitionKind.AssociationCreate -> Res.string.association_failed_create_title
      TransitionKind.AssociationMove,
      TransitionKind.AssociationMerge -> Res.string.association_failed_move_title
      TransitionKind.EraseGoogleData -> Res.string.sync_erase_failed_title
      TransitionKind.AssociationJoin -> Res.string.dataset_failed_join_title
      TransitionKind.Converge -> Res.string.dataset_failed_converge_title
      TransitionKind.WholeCopyReplace -> Res.string.dataset_failed_whole_copy_title
      TransitionKind.EraseGuest,
      TransitionKind.ErasedElsewhere,
      TransitionKind.EraseGoogleAccount -> null
    }

internal fun failedBody(kind: TransitionKind): StringResource? =
    when (kind) {
      TransitionKind.Startup -> Res.string.startup_error_body
      TransitionKind.Switch,
      TransitionKind.SignOut,
      TransitionKind.AssociationJoin,
      TransitionKind.Converge,
      TransitionKind.WholeCopyReplace -> Res.string.dataset_failed_body
      TransitionKind.AssociationInspect -> Res.string.association_inspect_failed_body
      TransitionKind.AssociationCreate,
      TransitionKind.AssociationMove,
      TransitionKind.AssociationMerge -> Res.string.association_failed_body
      TransitionKind.EraseGoogleData -> Res.string.sync_erase_failed_body
      TransitionKind.EraseGuest,
      TransitionKind.ErasedElsewhere,
      TransitionKind.EraseGoogleAccount -> null
    }

/**
 * Holds keyboard, D-pad and switch-access focus while it shows; the content cannot take it back.
 */
@Composable
private fun BlockingScreen(content: @Composable () -> Unit) {
  val trap = remember { FocusRequester() }
  // Moves focus (and the IME) out of the content, which may be inside a scroll container.
  LaunchedEffect(Unit) { trap.requestFocus() }
  Box(
      modifier =
          Modifier.fillMaxSize()
              .background(TallybookTheme.colors.canvas)
              .focusRequester(trap)
              .focusProperties { onExit = { cancelFocusChange() } }
              .focusGroup()
              // Touches must not reach the shell that is still composed underneath.
              .pointerInput(Unit) {
                awaitPointerEventScope {
                  while (true) {
                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                  }
                }
              }
  ) {
    content()
  }
}

@Composable
private fun FailureMessage(title: String, body: String, onRetry: () -> Unit) {
  MessageFrame(title = title, body = body) {
    TallybookButton(onClick = onRetry) { TallybookText(text = stringResource(Res.string.retry)) }
  }
}

@Composable
private fun MessageFrame(title: String, body: String, action: @Composable () -> Unit) {
  TallybookScreenFrame {
    Column(
        modifier = Modifier.fillMaxSize().semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement =
            Arrangement.spacedBy(TallybookTheme.spacing.space12, Alignment.CenterVertically),
    ) {
      TallybookText(
          text = title,
          modifier = Modifier.fillMaxWidth(),
          style = TallybookTheme.typography.title.copy(textAlign = TextAlign.Center),
      )
      TallybookText(
          text = body,
          modifier = Modifier.fillMaxWidth(),
          color = TallybookTheme.colors.foreground.secondary,
          style = TallybookTheme.typography.body.copy(textAlign = TextAlign.Center),
      )
      action()
    }
  }
}

// A store that cannot be read locks every account's dataset, so it names the reset.
internal fun guestErrorBody(reason: DataError): StringResource =
    if (reason is DataError.RetainedStoreUnreadable) Res.string.dataset_store_error_body
    else Res.string.dataset_guest_error_body

@Composable
private fun GuestErrorDialog(selection: StartupSelection.GuestWithError, onRetry: () -> Unit) {
  var dismissed by rememberSaveable(selection) { mutableStateOf(false) }
  TallybookConfirmationDialog(
      visible = !dismissed,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.dataset_guest_error_title),
              message = stringResource(guestErrorBody(selection.reason)),
              confirmLabel = stringResource(Res.string.retry),
              dismissLabel = stringResource(Res.string.close),
          ),
      onConfirm = onRetry,
      onDismiss = { dismissed = true },
  )
}
