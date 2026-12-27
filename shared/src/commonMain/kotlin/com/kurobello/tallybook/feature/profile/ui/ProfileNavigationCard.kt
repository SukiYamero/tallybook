package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.rememberTallybookTapFeedback
import com.kurobello.tallybook.core.ui.theme.TallybookTheme

@Composable
@Suppress("LongParameterList")
internal fun ProfileNavigationCard(
    icon: ImageVector,
    title: String,
    body: String,
    onClick: () -> Unit,
    accent: Color = TallybookTheme.colors.brand.primary,
    titleColor: Color = Color.Unspecified,
) {
  val interactionSource = remember { MutableInteractionSource() }
  val isPressed by interactionSource.collectIsPressedAsState()
  val tapFeedback = rememberTallybookTapFeedback()
  TallybookSurface(
      modifier =
          Modifier.fillMaxWidth()
              .defaultMinSize(minHeight = TallybookTheme.dimensions.minimumTouchTarget)
              .clickable(
                  interactionSource = interactionSource,
                  indication = null,
                  role = Role.Button,
                  onClick = {
                    tapFeedback.trigger()
                    onClick()
                  },
              ),
      isPressed = isPressed,
      hasTapFeedback = tapFeedback.isActive,
  ) {
    Row(
        modifier = Modifier.padding(TallybookTheme.spacing.space16),
        horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Image(
          imageVector = icon,
          contentDescription = null,
          modifier = Modifier.size(TallybookTheme.dimensions.iconLarge),
          colorFilter = ColorFilter.tint(accent),
      )
      Box(modifier = Modifier.weight(1f)) { ProfileCardText(title, body, titleColor = titleColor) }
      Image(
          imageVector = Lucide.ChevronRight,
          contentDescription = null,
          modifier = Modifier.size(TallybookTheme.dimensions.fieldIconSize),
          colorFilter = ColorFilter.tint(TallybookTheme.colors.foreground.tertiary),
      )
    }
  }
}

@Composable
internal fun ProfileCardText(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    titleColor: Color = Color.Unspecified,
) {
  Column(
      modifier = modifier,
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
  ) {
    TallybookText(title, color = titleColor, style = TallybookTheme.typography.bodyEmphasis)
    TallybookText(
        body,
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.bodySmall,
    )
  }
}
