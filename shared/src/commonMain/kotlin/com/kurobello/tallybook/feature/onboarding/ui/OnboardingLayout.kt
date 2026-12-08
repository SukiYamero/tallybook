package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
    content: @Composable ColumnScope.(Dp) -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
  TallybookScreenFrame(modifier = modifier) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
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
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = actions,
        )
      }
    }
  }
}

@Composable
internal fun OnboardingTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
  TallybookButton(
      onClick = onClick,
      modifier = modifier,
      enabled = enabled,
      colors =
          TallybookButtonDefaults.textColors()
              .copy(content = TallybookTheme.colors.foreground.secondary),
      content = content,
  )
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
internal fun OnboardingStatus(
    isBusy: Boolean,
    busyLabel: String,
    error: String?,
    modifier: Modifier = Modifier,
) {
  Column(
      modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    if (isBusy) {
      Row(
          horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space10),
          verticalAlignment = Alignment.CenterVertically,
      ) {
        CircularProgressIndicator(
            modifier = Modifier.size(TallybookTheme.dimensions.iconMedium),
            color = TallybookTheme.colors.brand.secondary,
            strokeWidth = TallybookTheme.dimensions.borderThin,
        )
        TallybookText(text = busyLabel, style = TallybookTheme.typography.bodySmall)
      }
    }
    if (!error.isNullOrBlank()) {
      TallybookText(
          text = error,
          color = TallybookTheme.colors.status.danger.base,
          style = TallybookTheme.typography.bodySmall.copy(textAlign = TextAlign.Center),
      )
    }
  }
}
