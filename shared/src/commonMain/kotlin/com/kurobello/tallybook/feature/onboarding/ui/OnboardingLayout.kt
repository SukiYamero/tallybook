package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import com.composables.icons.lucide.Coins
import com.composables.icons.lucide.Lucide
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookSurfaceStyle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.layout.TallybookScreenFrame
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme

@Composable
internal fun OnboardingLayout(
    modifier: Modifier = Modifier,
    backdrop: Modifier = Modifier,
    content: @Composable ColumnScope.(Dp) -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
  TallybookScreenFrame(modifier = modifier) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize().then(backdrop)) {
      val viewportHeight = maxHeight
      Column(
          modifier =
              Modifier.fillMaxWidth()
                  .verticalScroll(rememberScrollState())
                  .heightIn(min = viewportHeight),
          verticalArrangement = Arrangement.SpaceBetween,
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = TallybookTheme.spacing.space32),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          content(viewportHeight)
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = TallybookTheme.spacing.space10),
            verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = actions,
        )
      }
    }
  }
}

@Composable
internal fun OnboardingTextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
  TallybookButton(
      onClick = onClick,
      modifier = modifier,
      enabled = enabled,
      colors =
          TallybookButtonDefaults.textColors()
              .copy(content = TallybookTheme.colors.foreground.secondary),
  ) {
    TallybookText(
        text = text,
        style =
            TallybookTheme.typography.cardTitle.copy(
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            ),
    )
  }
}

@Composable
internal fun TallybookBrandMark(modifier: Modifier = Modifier) {
  TallybookSurface(
      modifier = modifier,
      style =
          TallybookSurfaceStyle(
              color = TallybookTheme.colors.brand.primary,
              contentColor = TallybookTheme.colors.brand.onPrimary,
              shape = RoundedCornerShape(TallybookTheme.radii.radius26),
              border = null,
              contentAlignment = Alignment.Center,
          ),
  ) {
    Icon(
        imageVector = Lucide.Coins,
        contentDescription = null,
        modifier = Modifier.size(OnboardingTokens.brandIcon),
        tint = TallybookTheme.colors.brand.onPrimary,
    )
  }
}

@Composable
internal fun OnboardingError(error: String?, modifier: Modifier = Modifier) {
  // The live region stays in the tree so an error that appears later is still announced.
  Box(
      modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
      contentAlignment = Alignment.Center,
  ) {
    if (!error.isNullOrBlank()) {
      TallybookText(
          text = error,
          color = TallybookTheme.colors.status.danger.base,
          style = TallybookTheme.typography.bodySmall.copy(textAlign = TextAlign.Center),
      )
    }
  }
}

@Composable
internal fun OnboardingTintedIcon(
    icon: ImageVector,
    accent: Color,
    shape: Shape,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
  TallybookSurface(
      modifier = modifier,
      style =
          TallybookSurfaceStyle(
              color = accent.copy(alpha = OnboardingTokens.permissionTintAlpha),
              contentColor = accent,
              shape = shape,
              border = null,
              contentAlignment = Alignment.Center,
          ),
  ) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(iconSize),
        tint = accent,
    )
  }
}
