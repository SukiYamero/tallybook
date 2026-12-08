package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.app_name
import tallybook.shared.generated.resources.onboarding_continue_guest
import tallybook.shared.generated.resources.onboarding_google_busy
import tallybook.shared.generated.resources.onboarding_guest_reassurance
import tallybook.shared.generated.resources.onboarding_not_now
import tallybook.shared.generated.resources.onboarding_welcome_subtitle

@Composable
internal fun WelcomeScreen(
    state: WelcomeUiState,
    onContinueWithGoogle: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
  OnboardingLayout(
      modifier = modifier,
      content = { viewportHeight -> WelcomeBrand(viewportHeight = viewportHeight) },
      actions = {
        OnboardingStatus(
            isBusy = state.isBusy,
            busyLabel = stringResource(Res.string.onboarding_google_busy),
            error = state.error,
        )
        GoogleSignInButton(
            onClick = onContinueWithGoogle,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        )
        OnboardingTextButton(
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        ) {
          TallybookText(
              text =
                  stringResource(
                      if (state.offersGuest) Res.string.onboarding_continue_guest
                      else Res.string.onboarding_not_now
                  ),
              style = TallybookTheme.typography.bodyEmphasis.copy(textAlign = TextAlign.Center),
          )
        }
        if (state.offersGuest) {
          TallybookText(
              text = stringResource(Res.string.onboarding_guest_reassurance),
              color = TallybookTheme.colors.foreground.secondary,
              style = TallybookTheme.typography.caption.copy(textAlign = TextAlign.Center),
          )
        }
      },
  )
}

@Composable
private fun WelcomeBrand(viewportHeight: Dp, modifier: Modifier = Modifier) {
  Column(
      modifier =
          modifier.heightIn(min = viewportHeight * OnboardingTokens.welcomeHeroViewportFraction),
      verticalArrangement =
          Arrangement.spacedBy(TallybookTheme.spacing.space24, Alignment.CenterVertically),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    TallybookBrandMark(modifier = Modifier.size(OnboardingTokens.brandMark))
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
