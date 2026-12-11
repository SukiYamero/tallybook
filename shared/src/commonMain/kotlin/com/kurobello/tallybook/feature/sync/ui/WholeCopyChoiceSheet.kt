package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.ui.component.LastWhileVisible
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookModalBottomSheet
import com.kurobello.tallybook.core.ui.component.TallybookProgressIndicator
import com.kurobello.tallybook.core.ui.component.TallybookSheetTitle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.sync.viewmodel.ChoiceProblem
import com.kurobello.tallybook.feature.sync.viewmodel.CopyComparison
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceActions
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceUiState
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyStep
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.choice_body
import tallybook.shared.generated.resources.choice_card_drive
import tallybook.shared.generated.resources.choice_card_this_phone
import tallybook.shared.generated.resources.choice_confirm_body
import tallybook.shared.generated.resources.choice_confirm_title
import tallybook.shared.generated.resources.choice_keep
import tallybook.shared.generated.resources.choice_loading
import tallybook.shared.generated.resources.choice_not_now
import tallybook.shared.generated.resources.choice_problem_cannot_protect
import tallybook.shared.generated.resources.choice_problem_drive_unreadable
import tallybook.shared.generated.resources.choice_problem_failed
import tallybook.shared.generated.resources.choice_problem_unavailable
import tallybook.shared.generated.resources.choice_title
import tallybook.shared.generated.resources.choice_use_drive
import tallybook.shared.generated.resources.retry

/**
 * Draws the whole-copy choice above the dataset session: it sits outside `key(sessionKey)` so the
 * replacement that renews the session cannot dismiss it from under the person.
 */
@Composable
internal fun WholeCopyChoiceSheetHost(viewModel: WholeCopyChoiceViewModel) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  WholeCopyChoiceSheetHost(uiState, viewModel)
}

@Composable
internal fun WholeCopyChoiceSheetHost(
    state: WholeCopyChoiceUiState,
    actions: WholeCopyChoiceActions,
) {
  // Keeps the last step while the sheet animates out after the state behind it clears.
  val shown =
      remember { LastWhileVisible<WholeCopyStep?>(null) }.resolve(state.isSheetVisible, state.step)
  TallybookModalBottomSheet(
      visible = state.isSheetVisible,
      paneTitle = stringResource(Res.string.choice_title),
      onDismiss = actions::onNotNow,
  ) {
    if (shown != null) WholeCopyChoiceContent(step = shown, actions = actions)
  }
  TallybookConfirmationDialog(
      visible = state.isConfirmingDrive,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.choice_confirm_title),
              message = stringResource(Res.string.choice_confirm_body),
              confirmLabel = stringResource(Res.string.choice_use_drive),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::onConfirmUseDrive,
      onDismiss = actions::onCancelUseDrive,
      confirmColors = TallybookButtonDefaults.destructiveColors(),
  )
}

@Composable
internal fun WholeCopyChoiceContent(
    step: WholeCopyStep,
    actions: WholeCopyChoiceActions,
    modifier: Modifier = Modifier,
) {
  Column(
      modifier =
          modifier
              .verticalScroll(rememberScrollState())
              .padding(
                  start = TallybookTheme.spacing.space20,
                  end = TallybookTheme.spacing.space20,
                  bottom = TallybookTheme.spacing.space16,
              ),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
  ) {
    TallybookSheetTitle(stringResource(Res.string.choice_title))
    when (step) {
      WholeCopyStep.Loading -> LoadingBody()
      is WholeCopyStep.Compare -> CompareBody(step.comparison, actions)
      is WholeCopyStep.ConfirmDrive -> CompareBody(step.comparison, actions)
      is WholeCopyStep.Problem -> ProblemBody(step.problem, actions)
    }
  }
}

@Composable
private fun LoadingBody() {
  val label = stringResource(Res.string.choice_loading)
  Column(
      modifier = Modifier.fillMaxWidth().padding(vertical = TallybookTheme.spacing.space16),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
  ) {
    TallybookProgressIndicator(contentDescription = label)
    TallybookText(
        text = label,
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.body,
    )
  }
}

@Composable
private fun CompareBody(comparison: CopyComparison, actions: WholeCopyChoiceActions) {
  TallybookText(
      text = stringResource(Res.string.choice_body),
      color = TallybookTheme.colors.foreground.secondary,
      style = TallybookTheme.typography.body,
  )
  CopyCardView(
      title = stringResource(Res.string.choice_card_this_phone),
      card = comparison.thisPhone,
  )
  if (comparison.drive != null) {
    CopyCardView(title = stringResource(Res.string.choice_card_drive), card = comparison.drive)
  } else {
    NoDriveCopyCard()
  }
  CompareActions(canUseDrive = comparison.drive != null, actions = actions)
}

@Composable
private fun CompareActions(canUseDrive: Boolean, actions: WholeCopyChoiceActions) {
  Column(
      modifier = Modifier.fillMaxWidth().padding(top = TallybookTheme.spacing.space8),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
  ) {
    KeepButton(actions)
    if (canUseDrive) {
      TallybookTextButton(onClick = actions::onAskUseDrive, modifier = Modifier.fillMaxWidth()) {
        TallybookText(text = stringResource(Res.string.choice_use_drive))
      }
    }
    TallybookTextButton(onClick = actions::onNotNow, modifier = Modifier.fillMaxWidth()) {
      TallybookText(text = stringResource(Res.string.choice_not_now))
    }
  }
}

/** The default action: first in reading order, filled and focused when the sheet opens. */
@Composable
private fun KeepButton(actions: WholeCopyChoiceActions) {
  val focus = remember { FocusRequester() }
  LaunchedEffect(focus) { focus.requestFocus() }
  TallybookButton(
      onClick = actions::onKeepThisPhone,
      modifier = Modifier.fillMaxWidth().focusRequester(focus),
  ) {
    TallybookText(text = stringResource(Res.string.choice_keep))
  }
}

@Composable
private fun ProblemBody(problem: ChoiceProblem, actions: WholeCopyChoiceActions) {
  TallybookText(
      text = stringResource(problem.message()),
      color = TallybookTheme.colors.foreground.secondary,
      style = TallybookTheme.typography.body,
  )
  Column(
      modifier = Modifier.fillMaxWidth().padding(top = TallybookTheme.spacing.space8),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
  ) {
    when {
      problem.offersKeep -> KeepButton(actions)
      problem.canRetry -> RetryButton(actions)
    }
    if (problem.offersKeep && problem.canRetry) {
      TallybookTextButton(onClick = actions::onRetry, modifier = Modifier.fillMaxWidth()) {
        TallybookText(text = stringResource(Res.string.retry))
      }
    }
    TallybookTextButton(onClick = actions::onNotNow, modifier = Modifier.fillMaxWidth()) {
      TallybookText(text = stringResource(Res.string.choice_not_now))
    }
  }
}

@Composable
private fun RetryButton(actions: WholeCopyChoiceActions) {
  TallybookButton(onClick = actions::onRetry, modifier = Modifier.fillMaxWidth()) {
    TallybookText(text = stringResource(Res.string.retry))
  }
}

private fun ChoiceProblem.message(): StringResource =
    when (this) {
      ChoiceProblem.CannotProtect -> Res.string.choice_problem_cannot_protect
      ChoiceProblem.DriveUnreadable -> Res.string.choice_problem_drive_unreadable
      ChoiceProblem.Failed -> Res.string.choice_problem_failed
      ChoiceProblem.Unavailable -> Res.string.choice_problem_unavailable
    }
