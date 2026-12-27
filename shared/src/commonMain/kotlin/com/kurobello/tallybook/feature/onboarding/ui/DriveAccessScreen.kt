package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookSurfaceStyle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.google_drive_logo
import tallybook.shared.generated.resources.onboarding_drive_allow
import tallybook.shared.generated.resources.onboarding_drive_files_body
import tallybook.shared.generated.resources.onboarding_drive_files_title
import tallybook.shared.generated.resources.onboarding_drive_private_body
import tallybook.shared.generated.resources.onboarding_drive_private_title
import tallybook.shared.generated.resources.onboarding_drive_title
import tallybook.shared.generated.resources.onboarding_not_now

@Composable
internal fun DriveAccessScreen(
    state: DriveAccessUiState,
    onAuthorize: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
  OnboardingLayout(
      modifier = modifier,
      content = { viewportHeight ->
        DriveExplanation(viewportHeight = viewportHeight, modifier = Modifier.fillMaxWidth())
      },
      actions = {
        OnboardingError(error = state.error)
        TallybookButton(
            onClick = onAuthorize,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        ) {
          TallybookText(
              text = stringResource(Res.string.onboarding_drive_allow),
              style = TallybookTheme.typography.bodyEmphasis.copy(textAlign = TextAlign.Center),
          )
        }
        OnboardingTextAction(
            text = stringResource(Res.string.onboarding_not_now),
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        )
      },
  )
}

@Composable
private fun DriveExplanation(viewportHeight: Dp, modifier: Modifier = Modifier) {
  Column(
      modifier = modifier.heightIn(min = viewportHeight * OnboardingTokens.heroViewportFraction),
      verticalArrangement =
          Arrangement.spacedBy(
              TallybookTheme.spacing.space24,
              BiasAlignment.Vertical(OnboardingTokens.driveContentVerticalBias),
          ),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    DriveBrandPair()
    TallybookText(
        text = stringResource(Res.string.onboarding_drive_title),
        modifier = Modifier.semantics { heading() },
        style = TallybookTheme.typography.headline.copy(textAlign = TextAlign.Center),
    )
    DrivePermissionCard(modifier = Modifier.fillMaxWidth())
  }
}

@Composable
private fun DriveBrandPair(modifier: Modifier = Modifier) {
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
                color = OnboardingTokens.googleContainer,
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

@Composable
private fun DrivePermissionCard(modifier: Modifier = Modifier) {
  TallybookSurface(modifier = modifier) {
    Column {
      DrivePermissionRow(
          icon = Lucide.FileText,
          accent = TallybookTheme.colors.brand.secondary,
          title = stringResource(Res.string.onboarding_drive_files_title),
          description = stringResource(Res.string.onboarding_drive_files_body),
          modifier = Modifier.fillMaxWidth(),
      )
      Spacer(
          modifier =
              Modifier.fillMaxWidth()
                  .height(TallybookTheme.dimensions.borderThin)
                  .background(TallybookTheme.colors.border.subtle),
      )
      DrivePermissionRow(
          icon = Lucide.Lock,
          accent = TallybookTheme.colors.status.info,
          title = stringResource(Res.string.onboarding_drive_private_title),
          description = stringResource(Res.string.onboarding_drive_private_body),
          modifier = Modifier.fillMaxWidth(),
      )
    }
  }
}

@Composable
private fun DrivePermissionRow(
    icon: ImageVector,
    accent: Color,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
) {
  Row(
      modifier =
          modifier.semantics(mergeDescendants = true) {}.padding(TallybookTheme.spacing.space16),
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
      verticalAlignment = Alignment.Top,
  ) {
    OnboardingTintedIcon(
        icon = icon,
        accent = accent,
        shape = RoundedCornerShape(TallybookTheme.radii.radius12),
        modifier = Modifier.size(OnboardingTokens.permissionIconContainer),
        iconSize = TallybookTheme.dimensions.iconMedium,
    )
    Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
    ) {
      TallybookText(text = title, style = TallybookTheme.typography.bodyEmphasis)
      TallybookText(
          text = description,
          color = TallybookTheme.colors.foreground.secondary,
          style = TallybookTheme.typography.bodySmall,
      )
    }
  }
}

@Preview
@Composable
internal fun DriveAccessPreview() {
  TallybookTheme { DriveAccessPreviewContent() }
}

@Preview
@Composable
internal fun DriveAccessDarkPreview() {
  TallybookTheme(darkTheme = true) { DriveAccessPreviewContent() }
}

@Preview
@Composable
internal fun DriveAccessBusyPreview() {
  TallybookTheme { DriveAccessPreviewContent(state = DriveAccessUiState(isBusy = true)) }
}

@Preview
@Composable
internal fun DriveAccessErrorPreview() {
  TallybookTheme {
    DriveAccessPreviewContent(
        state =
            DriveAccessUiState(
                error = "The required Drive permission was not granted. You can try again.",
            )
    )
  }
}

@Composable
private fun DriveAccessPreviewContent(state: DriveAccessUiState = DriveAccessUiState()) {
  DriveAccessScreen(state = state, onAuthorize = {}, onSkip = {})
}
