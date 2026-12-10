package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.ui.component.TallybookNoticeDialog
import com.kurobello.tallybook.core.ui.component.TallybookScreenSnackbar
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasedElsewhereNoticeViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.NoticeUiState
import kotlinx.coroutines.flow.Flow
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erased_elsewhere_body
import tallybook.shared.generated.resources.erased_elsewhere_body_unnamed
import tallybook.shared.generated.resources.erased_elsewhere_failed
import tallybook.shared.generated.resources.erased_elsewhere_ok
import tallybook.shared.generated.resources.erased_elsewhere_title
import tallybook.shared.generated.resources.retry

/**
 * What the reaction to an erase from another device shows: the notice, only on the welcome screen
 * ([onboarding]) so it never covers a dataset, and the snackbar of a failed reaction over whatever
 * screen is up. [failures] and [onRetry] come from the reaction.
 */
@Composable
internal fun ErasedElsewhereNoticeHost(
    viewModel: ErasedElsewhereNoticeViewModel,
    onboarding: Boolean,
    failures: Flow<Unit>,
    onRetry: () -> Unit,
) {
  val notice by viewModel.uiState.collectAsStateWithLifecycle()
  ErasedElsewhereNoticeContent(
      notice = notice,
      onboarding = onboarding,
      onUnderstood = viewModel::onUnderstood,
      failures = failures,
      onRetry = onRetry,
  )
}

@Composable
internal fun ErasedElsewhereNoticeContent(
    notice: NoticeUiState?,
    onboarding: Boolean,
    onUnderstood: () -> Unit,
    failures: Flow<Unit>,
    onRetry: () -> Unit,
) {
  ErasedElsewhereNoticeDialog(notice = notice.takeIf { onboarding }, onUnderstood = onUnderstood)
  ErasedElsewhereFailureSnackbar(failures = failures, onRetry = onRetry)
}

/** The dialog is the only dismissal: Back and the scrim do nothing. */
@Composable
internal fun ErasedElsewhereNoticeDialog(notice: NoticeUiState?, onUnderstood: () -> Unit) {
  TallybookNoticeDialog(
      visible = notice != null,
      title = stringResource(Res.string.erased_elsewhere_title),
      message = notice.bodyText(),
      buttonLabel = stringResource(Res.string.erased_elsewhere_ok),
      onConfirm = onUnderstood,
  )
}

@Composable
private fun NoticeUiState?.bodyText(): String {
  val device = this?.device
  return if (device == null) {
    stringResource(Res.string.erased_elsewhere_body_unnamed)
  } else {
    stringResource(Res.string.erased_elsewhere_body, device)
  }
}

/** A second failure replaces the first; the action runs [onRetry] once and closes it. */
@Composable
internal fun ErasedElsewhereFailureSnackbar(failures: Flow<Unit>, onRetry: () -> Unit) {
  var message by remember { mutableStateOf<TallybookSnackbarMessage?>(null) }
  var nextToken by remember { mutableLongStateOf(0L) }
  LaunchedEffect(failures) {
    failures.collect {
      message =
          TallybookSnackbarMessage(
              token = ++nextToken,
              revision = 0,
              message = getString(Res.string.erased_elsewhere_failed),
              duration = TallybookSnackbarDuration.Long,
              actionLabel = getString(Res.string.retry),
              status = TallybookSnackbarStatus.Error,
          )
    }
  }
  TallybookScreenSnackbar(
      message = message,
      isActive = true,
      onDismiss = { token -> if (message?.token == token) message = null },
      onAction = { token ->
        if (message?.token == token) {
          message = null
          onRetry()
        }
      },
  )
}
