package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import com.composables.icons.lucide.Info
import com.composables.icons.lucide.Lucide
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_profile_action
import tallybook.shared.generated.resources.erasure_requires_connection

/** The Google erasure entry: an action while the network is up, an explanation while it is not. */
@Immutable internal class EraseGoogleEntry(val available: Boolean, val onClick: () -> Unit)

/** The erase entry belongs to the linked Google card; a guest or a loading card has none. */
internal fun ProfileAccount.offersGoogleErase(): Boolean = this is ProfileAccount.Google

@Composable
internal fun GoogleEraseEntryRow(entry: EraseGoogleEntry) {
  if (entry.available) {
    TallybookTextButton(onClick = entry.onClick) {
      TallybookText(
          stringResource(Res.string.erasure_profile_action),
          color = TallybookTheme.colors.status.danger.base,
      )
    }
  } else {
    RequiresConnectionRow()
  }
}

@Composable
private fun RequiresConnectionRow() {
  val label = stringResource(Res.string.erasure_requires_connection)
  Row(
      // The icon and the text say the same thing: the row is read once, and it is not an action.
      modifier = Modifier.clearAndSetSemantics { contentDescription = label },
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Image(
        imageVector = Lucide.Info,
        contentDescription = label,
        modifier = Modifier.size(TallybookTheme.dimensions.iconSmall),
        colorFilter = ColorFilter.tint(TallybookTheme.colors.foreground.secondary),
    )
    TallybookText(
        label,
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.bodySmall,
    )
  }
}
