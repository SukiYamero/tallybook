package com.kurobello.tallybook.core.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.loading

/**
 * A [TallybookButton] for an action that runs after the tap. While [busy] it shows the app's
 * progress indicator before the label, which stays visible, and ignores clicks; it is drawn with
 * the disabled colors so the indicator reads on any button. The indicator's slot is always
 * reserved, so the button keeps its size when [busy] changes. The indicator is announced with the
 * `loading` string.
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
    Box(modifier = Modifier.size(TallybookTheme.dimensions.iconMedium)) {
      if (busy) {
        TallybookProgressIndicator(
            contentDescription = stringResource(Res.string.loading),
            modifier = Modifier.size(TallybookTheme.dimensions.iconMedium),
        )
      }
    }
    label()
  }
}
