package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookSurfaceStyle
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.painterResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.google_drive_logo

@Composable
internal fun DriveBrandPair(modifier: Modifier = Modifier) {
  Row(
      modifier = modifier,
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space20),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    TallybookBrandMark(modifier = Modifier.size(OnboardingTokens.driveMark))
    val outerDot = TallybookTheme.colors.border.base
    Row(
        horizontalArrangement = Arrangement.spacedBy(OnboardingTokens.driveDotSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      listOf(outerDot, TallybookTheme.colors.foreground.faint, outerDot).forEach { color ->
        Box(modifier = Modifier.size(OnboardingTokens.driveDot).background(color, CircleShape))
      }
    }
    val driveTileShape = RoundedCornerShape(TallybookTheme.radii.radius20)
    TallybookSurface(
        modifier =
            Modifier.dropShadow(
                    shape = driveTileShape,
                    shadow =
                        Shadow(
                            radius = OnboardingTokens.googleShadowRadius,
                            color = OnboardingTokens.googleShadowColor,
                            offset = DpOffset(0.dp, OnboardingTokens.googleShadowOffsetY),
                        ),
                )
                .size(OnboardingTokens.driveMark),
        style =
            TallybookSurfaceStyle(
                color = OnboardingTokens.driveTileContainer,
                contentColor = OnboardingTokens.googleContent,
                shape = driveTileShape,
                border = null,
                contentAlignment = Alignment.Center,
            ),
    ) {
      Image(
          painter = painterResource(Res.drawable.google_drive_logo),
          contentDescription = null,
          modifier = Modifier.size(OnboardingTokens.driveLogo),
      )
    }
  }
}
