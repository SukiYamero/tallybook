package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.viewmodel.NoticeUiState

private const val LARGE_FONT_SCALE = 2f

@Composable
private fun NoticePreview(notice: NoticeUiState, dark: Boolean, largeText: Boolean = false) {
  val density = LocalDensity.current
  CompositionLocalProvider(
      LocalDensity provides
          Density(density.density, fontScale = if (largeText) LARGE_FONT_SCALE else 1f)
  ) {
    TallybookTheme(darkTheme = dark) {
      Box(modifier = Modifier.fillMaxSize()) {
        ErasedElsewhereNoticeDialog(notice = notice, onUnderstood = {})
      }
    }
  }
}

@Preview
@Composable
internal fun ErasedElsewhereNamedPreview() = NoticePreview(NoticeUiState("Pixel 8"), dark = false)

@Preview
@Composable
internal fun ErasedElsewhereNamedDarkPreview() =
    NoticePreview(NoticeUiState("Pixel 8"), dark = true)

@Preview
@Composable
internal fun ErasedElsewhereUnnamedPreview() = NoticePreview(NoticeUiState(null), dark = false)

@Preview
@Composable
internal fun ErasedElsewhereUnnamedDarkPreview() = NoticePreview(NoticeUiState(null), dark = true)

@Preview
@Composable
internal fun ErasedElsewhereLargeTextPreview() =
    NoticePreview(NoticeUiState("Pixel 8"), dark = false, largeText = true)
