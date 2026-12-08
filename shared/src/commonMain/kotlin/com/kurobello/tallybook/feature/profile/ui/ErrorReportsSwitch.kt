package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessage
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessageContent
import com.kurobello.tallybook.core.ui.component.TallybookSwitchRow
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileActions
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSetting
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileUiState
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_error_reports
import tallybook.shared.generated.resources.profile_save_error

@Composable
internal fun ErrorReportsSwitch(uiState: ProfileUiState, actions: ProfileActions) {
  Column(verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4)) {
    TallybookSwitchRow(
        label = stringResource(Res.string.profile_error_reports),
        checked = uiState.errorReportsEnabled,
        onCheckedChange = actions::onErrorReportsChanged,
        enabled = uiState.canEdit,
    )
    if (uiState.failedWrite == ProfileSetting.ERROR_REPORTS) {
      TallybookFieldMessageContent(
          TallybookFieldMessage.Error(stringResource(Res.string.profile_save_error))
      )
    }
  }
}
