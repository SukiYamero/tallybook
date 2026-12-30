package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import com.composables.icons.lucide.Trash2
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_profile_action
import tallybook.shared.generated.resources.erasure_profile_body
import tallybook.shared.generated.resources.erasure_requires_connection

/** The Google erasure entry: an action while the network is up, an explanation while it is not. */
@Immutable internal class EraseGoogleEntry(val available: Boolean, val onClick: () -> Unit)

@Composable
internal fun GoogleEraseCard(entry: EraseGoogleEntry) {
  if (entry.available) {
    ProfileNavigationCard(
        icon = Lucide.Trash2,
        title = stringResource(Res.string.erasure_profile_action),
        body = stringResource(Res.string.erasure_profile_body),
        onClick = entry.onClick,
        accent = TallybookTheme.colors.status.danger.base,
        titleColor = TallybookTheme.colors.status.danger.base,
    )
  } else {
    TallybookSurface(modifier = Modifier.fillMaxWidth()) {
      RequiresConnectionRow(modifier = Modifier.padding(TallybookTheme.spacing.space16))
    }
  }
}

@Composable
private fun RequiresConnectionRow(modifier: Modifier = Modifier) {
  val label = stringResource(Res.string.erasure_requires_connection)
  Row(
      // The icon and the text say the same thing: the row is read once, and it is not an action.
      modifier = modifier.clearAndSetSemantics { contentDescription = label },
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Image(
        imageVector = Lucide.Info,
        contentDescription = null,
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
