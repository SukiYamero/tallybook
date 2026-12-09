package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessage
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessageContent
import com.kurobello.tallybook.core.ui.component.TallybookSwitchRow
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.LocalAccessSetting
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_local_access_label
import tallybook.shared.generated.resources.profile_local_access_off
import tallybook.shared.generated.resources.profile_local_access_on
import tallybook.shared.generated.resources.profile_local_access_unavailable
import tallybook.shared.generated.resources.profile_save_error
import tallybook.shared.generated.resources.retry

@Composable
internal fun LocalAccessRow(
    setting: LocalAccessSetting,
    onChange: (Boolean) -> Unit,
    onRetry: () -> Unit,
) {
  val ready = setting as? LocalAccessSetting.Ready
  Column(verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4)) {
    TallybookSwitchRow(
        label = stringResource(Res.string.profile_local_access_label),
        checked = ready?.enabled == true,
        onCheckedChange = onChange,
        supportingText =
            ready?.let {
              stringResource(
                  if (it.enabled) Res.string.profile_local_access_on
                  else Res.string.profile_local_access_off
              )
            },
        enabled = ready != null && !ready.isSaving,
    )
    if (ready?.saveFailed == true) {
      TallybookFieldMessageContent(
          TallybookFieldMessage.Error(stringResource(Res.string.profile_save_error))
      )
    }
    if (setting == LocalAccessSetting.Unavailable) {
      TallybookFieldMessageContent(
          TallybookFieldMessage.Error(stringResource(Res.string.profile_local_access_unavailable))
      )
      TallybookTextButton(onRetry) { TallybookText(stringResource(Res.string.retry)) }
    }
  }
}
