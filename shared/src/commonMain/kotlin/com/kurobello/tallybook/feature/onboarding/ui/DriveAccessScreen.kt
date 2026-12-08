package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Cloud
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldCheck
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookSurfaceStyle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.back
import tallybook.shared.generated.resources.onboarding_drive_allow
import tallybook.shared.generated.resources.onboarding_drive_busy
import tallybook.shared.generated.resources.onboarding_drive_description
import tallybook.shared.generated.resources.onboarding_drive_files_body
import tallybook.shared.generated.resources.onboarding_drive_files_title
import tallybook.shared.generated.resources.onboarding_drive_private_body
import tallybook.shared.generated.resources.onboarding_drive_private_title
import tallybook.shared.generated.resources.onboarding_drive_revocable
import tallybook.shared.generated.resources.onboarding_drive_skip_reassurance
import tallybook.shared.generated.resources.onboarding_drive_title
import tallybook.shared.generated.resources.onboarding_not_now
import tallybook.shared.generated.resources.onboarding_selected_account

@Composable
internal fun DriveAccessScreen(
    state: DriveAccessUiState,
    onAuthorize: () -> Unit,
    onSkip: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
  OnboardingLayout(
      modifier = modifier,
      content = {
        OnboardingTextButton(onClick = onBack, modifier = Modifier.align(Alignment.Start)) {
          Icon(
              imageVector = Lucide.ArrowLeft,
              contentDescription = null,
              modifier = Modifier.size(TallybookTheme.dimensions.iconMedium),
          )
          TallybookText(
              text = stringResource(Res.string.back),
              style = TallybookTheme.typography.label,
          )
        }
        DriveExplanation(state = state, modifier = Modifier.fillMaxWidth())
      },
      actions = {
        OnboardingStatus(
            isBusy = state.isBusy,
            busyLabel = stringResource(Res.string.onboarding_drive_busy),
            error = state.error,
        )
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
        OnboardingTextButton(
            onClick = onSkip,
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.isBusy,
        ) {
          TallybookText(
              text = stringResource(Res.string.onboarding_not_now),
              style = TallybookTheme.typography.bodyEmphasis,
          )
        }
        TallybookText(
            text = stringResource(Res.string.onboarding_drive_skip_reassurance),
            color = TallybookTheme.colors.foreground.secondary,
            style = TallybookTheme.typography.caption.copy(textAlign = TextAlign.Center),
        )
      },
  )
}

@Composable
private fun DriveExplanation(state: DriveAccessUiState, modifier: Modifier = Modifier) {
  Column(
      modifier = modifier,
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space24),
      horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    DriveBrandPair()
    Column(
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      TallybookText(
          text = stringResource(Res.string.onboarding_drive_title),
          modifier = Modifier.semantics { heading() },
          style = TallybookTheme.typography.headline.copy(textAlign = TextAlign.Center),
      )
      TallybookText(
          text = stringResource(Res.string.onboarding_drive_description),
          color = TallybookTheme.colors.foreground.secondary,
          style = TallybookTheme.typography.body.copy(textAlign = TextAlign.Center),
      )
      if (!state.accountEmail.isNullOrBlank()) {
        TallybookText(
            text = stringResource(Res.string.onboarding_selected_account, state.accountEmail),
            color = TallybookTheme.colors.foreground.secondary,
            style = TallybookTheme.typography.bodySmall.copy(textAlign = TextAlign.Center),
        )
      }
    }
    DrivePermissionCard(modifier = Modifier.fillMaxWidth())
    TallybookText(
        text = stringResource(Res.string.onboarding_drive_revocable),
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.caption.copy(textAlign = TextAlign.Center),
    )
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
    TallybookSurface(
        modifier = Modifier.size(OnboardingTokens.driveMark),
        style =
            TallybookSurfaceStyle(
                color = TallybookTheme.colors.surface.raised,
                contentColor = TallybookTheme.colors.status.info,
                shape = RoundedCornerShape(TallybookTheme.radii.radius20),
                border = null,
                contentAlignment = Alignment.Center,
            ),
    ) {
      Icon(
          imageVector = Lucide.Cloud,
          contentDescription = null,
          modifier = Modifier.size(OnboardingTokens.driveIcon),
          tint = TallybookTheme.colors.status.info,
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
          icon = Lucide.ShieldCheck,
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
    TallybookSurface(
        modifier = Modifier.size(OnboardingTokens.permissionIconContainer),
        style =
            TallybookSurfaceStyle(
                color = TallybookTheme.colors.surface.raised,
                contentColor = TallybookTheme.colors.brand.secondary,
                shape = RoundedCornerShape(TallybookTheme.radii.radius12),
                border = null,
                contentAlignment = Alignment.Center,
            ),
    ) {
      Icon(
          imageVector = icon,
          contentDescription = null,
          modifier = Modifier.size(TallybookTheme.dimensions.iconMedium),
          tint = TallybookTheme.colors.brand.secondary,
      )
    }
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
                accountEmail = "person@example.com",
                error = "The required Drive permission was not granted. You can try again.",
            )
    )
  }
}

@Composable
private fun DriveAccessPreviewContent(state: DriveAccessUiState = DriveAccessUiState()) {
  DriveAccessScreen(state = state, onAuthorize = {}, onSkip = {}, onBack = {})
}
