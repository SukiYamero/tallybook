package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.ui.theme.TallybookTheme

private const val LARGE_FONT_SCALE = 2f

@Composable
private fun EntryPreview(available: Boolean, largeText: Boolean = false) {
  val density = LocalDensity.current
  CompositionLocalProvider(
      LocalDensity provides
          Density(density.density, fontScale = if (largeText) LARGE_FONT_SCALE else 1f)
  ) {
    Column {
      listOf(false, true).forEach { dark ->
        TallybookTheme(darkTheme = dark) {
          Box(Modifier.background(TallybookTheme.colors.surface.card).padding(16.dp)) {
            GoogleEraseEntryRow(EraseGoogleEntry(available, onClick = {}))
          }
        }
      }
    }
  }
}

@Preview @Composable internal fun ErasureEntryOnlinePreview() = EntryPreview(available = true)

@Preview @Composable internal fun ErasureEntryOfflinePreview() = EntryPreview(available = false)

@Preview
@Composable
internal fun ErasureEntryOfflineLargeTextPreview() =
    EntryPreview(available = false, largeText = true)
