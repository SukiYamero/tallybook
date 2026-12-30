package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import com.kurobello.tallybook.core.ui.component.TallybookBusyButton
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingTask
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.onboarding_drive_allow
import tallybook.shared.generated.resources.onboarding_drive_body
import tallybook.shared.generated.resources.onboarding_drive_skip
import tallybook.shared.generated.resources.onboarding_drive_title
import tallybook.shared.generated.resources.onboarding_drive_use_another_account

private const val PREVIEW_EMAIL = "name@example.com"

@Composable
internal fun DriveAccessScreen(
    state: DriveAccessUiState,
    onAuthorize: () -> Unit,
    onSkip: () -> Unit,
    onUseAnotherAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
  OnboardingLayout(
      modifier = modifier,
      content = { viewportHeight ->
        DriveExplanation(
            state = state,
            onUseAnotherAccount = onUseAnotherAccount,
            viewportHeight = viewportHeight,
            modifier = Modifier.fillMaxWidth(),
        )
      },
      actions = {
        OnboardingError(error = state.error)
        TallybookBusyButton(
            onClick = onAuthorize,
            busy = state.isConnecting,
            enabled = !state.isBusy,
            modifier = Modifier.fillMaxWidth(),
        ) {
          TallybookText(
              text = stringResource(Res.string.onboarding_drive_allow),
              style = TallybookTheme.typography.bodyEmphasis.copy(textAlign = TextAlign.Center),
          )
        }
        OnboardingTextAction(
            text = stringResource(Res.string.onboarding_drive_skip),
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        )
      },
  )
}

@Composable
private fun DriveExplanation(
    state: DriveAccessUiState,
    onUseAnotherAccount: () -> Unit,
    viewportHeight: Dp,
    modifier: Modifier = Modifier,
) {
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
    TallybookText(
        text = stringResource(Res.string.onboarding_drive_body),
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.body.copy(textAlign = TextAlign.Center),
    )
    DriveChosenAccount(
        email = state.email,
        onUseAnotherAccount = onUseAnotherAccount,
        enabled = !state.isBusy,
    )
  }
}

@Composable
private fun DriveChosenAccount(
    email: String,
    onUseAnotherAccount: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
  Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
    TallybookText(
        text = email,
        style = TallybookTheme.typography.bodySmall.copy(textAlign = TextAlign.Center),
    )
    TallybookTextButton(onClick = onUseAnotherAccount, enabled = enabled) {
      TallybookText(
          text = stringResource(Res.string.onboarding_drive_use_another_account),
          style = TallybookTheme.typography.bodySmall.copy(textAlign = TextAlign.Center),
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
  TallybookTheme {
    DriveAccessPreviewContent(
        state = DriveAccessUiState(PREVIEW_EMAIL, task = OnboardingTask.ConnectingDrive)
    )
  }
}

@Preview
@Composable
internal fun DriveAccessErrorPreview() {
  TallybookTheme {
    DriveAccessPreviewContent(
        state =
            DriveAccessUiState(
                email = PREVIEW_EMAIL,
                error = "The required Google Drive permission was not granted. You can try again.",
            )
    )
  }
}

@Composable
private fun DriveAccessPreviewContent(
    state: DriveAccessUiState = DriveAccessUiState(PREVIEW_EMAIL)
) {
  DriveAccessScreen(state = state, onAuthorize = {}, onSkip = {}, onUseAnotherAccount = {})
}
