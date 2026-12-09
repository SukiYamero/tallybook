package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileActions
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileGuestErase
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.profile_guest_erase_accounts_note
import tallybook.shared.generated.resources.profile_guest_erase_action
import tallybook.shared.generated.resources.profile_guest_erase_body
import tallybook.shared.generated.resources.profile_guest_erase_confirm
import tallybook.shared.generated.resources.profile_guest_erase_title

@Composable
internal fun GuestEraseCard(state: ProfileGuestErase, actions: ProfileActions) {
  TallybookSurface(modifier = Modifier.fillMaxWidth()) {
    Row(modifier = Modifier.padding(horizontal = TallybookTheme.spacing.space8)) {
      TallybookTextButton(onClick = actions::onGuestEraseRequested, enabled = !state.isErasing) {
        TallybookText(
            stringResource(Res.string.profile_guest_erase_action),
            color = TallybookTheme.colors.status.danger.base,
        )
      }
    }
  }
}

@Composable
internal fun GuestEraseDialog(state: ProfileGuestErase, actions: ProfileActions) {
  if (!state.isOffered) return
  val body = stringResource(Res.string.profile_guest_erase_body)
  val message =
      if (state.phoneHoldsAccounts) {
        "$body ${stringResource(Res.string.profile_guest_erase_accounts_note)}"
      } else {
        body
      }
  TallybookConfirmationDialog(
      visible = state.isConfirming,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.profile_guest_erase_title),
              message = message,
              confirmLabel = stringResource(Res.string.profile_guest_erase_confirm),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = actions::onGuestEraseConfirmed,
      onDismiss = actions::onGuestEraseDismissed,
      confirmColors = TallybookButtonDefaults.destructiveColors(),
  )
}
