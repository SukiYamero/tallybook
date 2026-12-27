package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Trash2
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.guesterase.ui.LocalGuestEraseEntry
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_guest_erase_action
import tallybook.shared.generated.resources.profile_guest_erase_body

@Composable
internal fun GuestEraseCard() {
  val entry = LocalGuestEraseEntry.current
  ProfileNavigationCard(
      icon = Lucide.Trash2,
      title = stringResource(Res.string.profile_guest_erase_action),
      body = stringResource(Res.string.profile_guest_erase_body),
      onClick = entry::onOpenGuestErase,
      accent = TallybookTheme.colors.status.danger.base,
      titleColor = TallybookTheme.colors.status.danger.base,
  )
}
