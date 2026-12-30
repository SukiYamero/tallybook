package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.app_name
import tallybook.shared.generated.resources.onboarding_continue_guest
import tallybook.shared.generated.resources.onboarding_not_now
import tallybook.shared.generated.resources.onboarding_welcome_subtitle

private const val HALF_LUMINANCE = 0.5f

@Composable
internal fun WelcomeScreen(
    state: WelcomeUiState,
    onContinueWithGoogle: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
  OnboardingLayout(
      modifier = modifier,
      backdrop =
          Modifier.welcomeGlow(
              color = TallybookTheme.colors.brand.primary,
              canvas = TallybookTheme.colors.canvas,
          ),
      content = { viewportHeight -> WelcomeBrand(viewportHeight = viewportHeight) },
      actions = {
        OnboardingError(error = state.error)
        GoogleSignInButton(
            onClick = onContinueWithGoogle,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        )
        OnboardingTextAction(
            text =
                stringResource(
                    if (state.offersGuest) Res.string.onboarding_continue_guest
                    else Res.string.onboarding_not_now
                ),
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        )
        LegalNotice(modifier = Modifier.fillMaxWidth().padding(top = TallybookTheme.spacing.space6))
      },
  )
}

@Composable
private fun WelcomeBrand(viewportHeight: Dp, modifier: Modifier = Modifier) {
  Column(
      modifier = modifier.heightIn(min = viewportHeight * OnboardingTokens.heroViewportFraction),
      verticalArrangement =
          Arrangement.spacedBy(TallybookTheme.spacing.space24, Alignment.CenterVertically),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    TallybookBrandMark(
        modifier =
            Modifier.dropShadow(
                    shape = RoundedCornerShape(TallybookTheme.radii.radius26),
                    shadow =
                        Shadow(
                            radius = OnboardingTokens.brandMarkGlowRadius,
                            color = TallybookTheme.colors.brand.primary,
                            offset = DpOffset(0.dp, OnboardingTokens.brandMarkGlowOffsetY),
                            alpha = OnboardingTokens.brandMarkGlowAlpha,
                        ),
                )
                .size(OnboardingTokens.brandMark)
    )
    Column(
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      TallybookText(
          text = stringResource(Res.string.app_name),
          modifier = Modifier.semantics { heading() },
          style = OnboardingTokens.welcomeTitle.copy(textAlign = TextAlign.Center),
      )
      TallybookText(
          text = stringResource(Res.string.onboarding_welcome_subtitle),
          color = TallybookTheme.colors.foreground.secondary,
          style = TallybookTheme.typography.body.copy(textAlign = TextAlign.Center),
      )
    }
  }
}

private fun Modifier.welcomeGlow(color: Color, canvas: Color): Modifier = drawBehind {
  // The same green reads far brighter against the dark canvas, so the glow follows the canvas.
  val alpha =
      if (canvas.luminance() > HALF_LUMINANCE) OnboardingTokens.welcomeGlowAlphaOnLight
      else OnboardingTokens.welcomeGlowAlphaOnDark
  val center = Offset(size.width / 2, OnboardingTokens.welcomeGlowCenterY.toPx())
  drawCircle(
      brush =
          Brush.radialGradient(
              colors = listOf(color.copy(alpha = alpha), Color.Transparent),
              center = center,
              radius = OnboardingTokens.welcomeGlowRadius.toPx(),
          ),
      radius = OnboardingTokens.welcomeGlowRadius.toPx(),
      center = center,
  )
}

@Preview
@Composable
internal fun WelcomePreview() {
  TallybookTheme { WelcomePreviewContent() }
}

@Preview
@Composable
internal fun WelcomeDarkPreview() {
  TallybookTheme(darkTheme = true) { WelcomePreviewContent() }
}

@Preview
@Composable
internal fun WelcomeFromProfilePreview() {
  TallybookTheme { WelcomePreviewContent(state = WelcomeUiState(offersGuest = false)) }
}

@Preview
@Composable
internal fun WelcomeBusyPreview() {
  TallybookTheme { WelcomePreviewContent(state = WelcomeUiState(isBusy = true)) }
}

@Composable
private fun WelcomePreviewContent(state: WelcomeUiState = WelcomeUiState()) {
  WelcomeScreen(state = state, onContinueWithGoogle = {}, onSkip = {})
}
