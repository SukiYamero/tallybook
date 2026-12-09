package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.ui.dataset.DatasetTransitionHost
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingActions

private val PREVIEW_HOST_HEIGHT = 480.dp

private object PreviewBackupsMissingActions : BackupsMissingActions {
  override fun onBackUpAgain() = Unit

  override fun onNotNow() = Unit

  override fun onAskErase() = Unit

  override fun onConfirmErase() = Unit

  override fun onCancelErase() = Unit
}

@Preview
@Composable
internal fun BackupsMissingSheetPreview() = LightAndDark {
  Box(Modifier.background(TallybookTheme.colors.surface.card)) {
    BackupsMissingSheetContent(actions = PreviewBackupsMissingActions)
  }
}

@Preview
@Composable
internal fun BackupsMissingEraseWorkingPreview() =
    TransitionPreview(TransitionState.Working(TransitionKind.EraseGoogleData))

@Preview
@Composable
internal fun BackupsMissingEraseFailedPreview() =
    TransitionPreview(TransitionState.Failed(TransitionKind.EraseGoogleData) {})

@Composable
private fun TransitionPreview(state: TransitionState) = LightAndDark {
  DatasetTransitionHost(
      state = state,
      onSignOut = {},
      onRetrySelection = {},
      content = { Box(Modifier.fillMaxWidth().height(PREVIEW_HOST_HEIGHT)) },
  )
}

@Composable
private fun LightAndDark(content: @Composable () -> Unit) {
  Column {
    TallybookTheme(darkTheme = false) { Box(Modifier.height(PREVIEW_HOST_HEIGHT)) { content() } }
    TallybookTheme(darkTheme = true) { Box(Modifier.height(PREVIEW_HOST_HEIGHT)) { content() } }
  }
}
