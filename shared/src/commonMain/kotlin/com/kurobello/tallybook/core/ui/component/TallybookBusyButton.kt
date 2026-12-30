package com.kurobello.tallybook.core.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.loading

/**
 * A [TallybookButton] for an action that runs after the tap. While [busy] it ignores clicks and the
 * app's progress indicator takes the place of the label; it is drawn with the disabled colors so
 * the indicator reads on any button. The label is still laid out and read by screen readers, so the
 * button keeps its size and name when [busy] changes. The indicator is announced with the `loading`
 * string.
 */
@Composable
@Suppress("LongParameterList")
internal fun TallybookBusyButton(
    onClick: () -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: TallybookButtonColors = TallybookButtonDefaults.primaryColors(),
    contentPadding: PaddingValues = TallybookButtonDefaults.contentPadding,
    label: @Composable RowScope.() -> Unit,
) {
  TallybookButton(
      onClick = onClick,
      modifier = modifier,
      enabled = enabled && !busy,
      colors = colors,
      contentPadding = contentPadding,
  ) {
    Box(contentAlignment = Alignment.Center) {
      Row(
          modifier = Modifier.drawWithContent { if (!busy) drawContent() },
          horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
          verticalAlignment = Alignment.CenterVertically,
          content = label,
      )
      if (busy) {
        TallybookProgressIndicator(
            contentDescription = stringResource(Res.string.loading),
            modifier = Modifier.size(TallybookTheme.dimensions.iconMedium),
        )
      }
    }
  }
}
