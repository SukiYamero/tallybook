package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.kurobello.tallybook.core.ui.theme.TallybookTheme

@Preview
@Composable
internal fun ProfileUnfinishedErasurePreview() {
  Column {
    listOf(false, true).forEach { dark ->
      TallybookTheme(darkTheme = dark) {
        PendingEraseCard(PendingEraseEntry(PendingEraseAction.Retry) {})
        PendingEraseCard(PendingEraseEntry(PendingEraseAction.SignIn) {})
      }
    }
  }
}
