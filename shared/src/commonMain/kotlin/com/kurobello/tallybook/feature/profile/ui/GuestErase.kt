package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.guesterase.ui.LocalGuestEraseEntry
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_guest_erase_action

@Composable
internal fun GuestEraseCard() {
  val entry = LocalGuestEraseEntry.current
  TallybookSurface(modifier = Modifier.fillMaxWidth()) {
    Row(modifier = Modifier.padding(horizontal = TallybookTheme.spacing.space8)) {
      TallybookTextButton(onClick = entry::onOpenGuestErase) {
        TallybookText(
            stringResource(Res.string.profile_guest_erase_action),
            color = TallybookTheme.colors.status.danger.base,
        )
      }
    }
  }
}
