package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.data.dataset.LocalEraseRefusal
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookButtonColors
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookModalBottomSheet
import com.kurobello.tallybook.core.ui.component.TallybookSheetTitle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingActions
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingUiState
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingViewModel
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.sync_backups_missing_back_up_again
import tallybook.shared.generated.resources.sync_backups_missing_body
import tallybook.shared.generated.resources.sync_backups_missing_erase
import tallybook.shared.generated.resources.sync_backups_missing_erase_confirm_action
import tallybook.shared.generated.resources.sync_backups_missing_erase_confirm_body
import tallybook.shared.generated.resources.sync_backups_missing_erase_confirm_title
import tallybook.shared.generated.resources.sync_backups_missing_erase_refused
import tallybook.shared.generated.resources.sync_backups_missing_erase_unchecked
import tallybook.shared.generated.resources.sync_backups_missing_not_now
import tallybook.shared.generated.resources.sync_backups_missing_title

internal val eraseRefusalCopy: Map<LocalEraseRefusal, StringResource> =
    mapOf(
        LocalEraseRefusal.GuestCopyDiverged to Res.string.sync_backups_missing_erase_refused,
        LocalEraseRefusal.GuestCopyUnchecked to Res.string.sync_backups_missing_erase_unchecked,
    )

/**
 * Draws the D3 choice above the dataset session: it sits outside `key(sessionKey)` so the erase
 * that closes the session cannot dismiss it from under the person.
 */
@Composable
internal fun BackupsMissingSheetHost(viewModel: BackupsMissingViewModel) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  BackupsMissingSheetHost(uiState, viewModel)
}

@Composable
internal fun BackupsMissingSheetHost(state: BackupsMissingUiState, actions: BackupsMissingActions) {
  TallybookModalBottomSheet(
      visible = state.isSheetVisible,
      paneTitle = stringResource(Res.string.sync_backups_missing_title),
      onDismiss = actions::onNotNow,
  ) {
    BackupsMissingSheetContent(actions = actions, eraseRefusal = state.eraseRefusal)
  }
  TallybookConfirmationDialog(
      visible = state.isConfirmingErase,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.sync_backups_missing_erase_confirm_title),
              message = stringResource(Res.string.sync_backups_missing_erase_confirm_body),
              confirmLabel = stringResource(Res.string.sync_backups_missing_erase_confirm_action),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::onConfirmErase,
      onDismiss = actions::onCancelErase,
      confirmColors = TallybookButtonDefaults.destructiveColors(),
  )
}

@Composable
internal fun BackupsMissingSheetContent(
    actions: BackupsMissingActions,
    modifier: Modifier = Modifier,
    eraseRefusal: LocalEraseRefusal? = null,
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
    TallybookSheetTitle(stringResource(Res.string.sync_backups_missing_title))
    TallybookText(
        text = stringResource(Res.string.sync_backups_missing_body),
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.body,
    )
    if (eraseRefusal != null) {
      TallybookText(
          text = stringResource(eraseRefusalCopy.getValue(eraseRefusal)),
          color = TallybookTheme.colors.status.danger.base,
          style = TallybookTheme.typography.body,
      )
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = TallybookTheme.spacing.space8),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
    ) {
      TallybookButton(onClick = actions::onBackUpAgain, modifier = Modifier.fillMaxWidth()) {
        TallybookText(text = stringResource(Res.string.sync_backups_missing_back_up_again))
      }
      TallybookTextButton(onClick = actions::onNotNow, modifier = Modifier.fillMaxWidth()) {
        TallybookText(text = stringResource(Res.string.sync_backups_missing_not_now))
      }
      TallybookButton(
          onClick = actions::onAskErase,
          modifier = Modifier.fillMaxWidth(),
          colors = eraseColors(),
      ) {
        TallybookText(text = stringResource(Res.string.sync_backups_missing_erase))
      }
    }
  }
}

@Composable
private fun eraseColors(): TallybookButtonColors =
    TallybookButtonDefaults.textColors().copy(content = TallybookTheme.colors.status.danger.base)
