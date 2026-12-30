package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.ui.theme.TallybookTheme

@Preview
@Composable
internal fun WelcomeCompactLargeTextPreview() {
  CompactLargeTextPreview {
    WelcomeScreen(state = WelcomeUiState(), onContinueWithGoogle = {}, onSkip = {})
  }
}

@Preview
@Composable
internal fun DriveAccessCompactLargeTextPreview() {
  CompactLargeTextPreview {
    DriveAccessScreen(
        state = DriveAccessUiState("name@example.com"),
        onAuthorize = {},
        onSkip = {},
        onUseAnotherAccount = {},
    )
  }
}

@Suppress("MagicNumber")
@Composable
private fun CompactLargeTextPreview(content: @Composable () -> Unit) {
  val density = LocalDensity.current
  CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
    Box(modifier = Modifier.size(width = 320.dp, height = 480.dp)) {
      TallybookTheme(content = content)
    }
  }
}
