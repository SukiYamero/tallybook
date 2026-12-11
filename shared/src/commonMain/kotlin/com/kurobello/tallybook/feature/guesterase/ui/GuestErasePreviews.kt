package com.kurobello.tallybook.feature.guesterase.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseActions
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseUiState

private object PreviewActions : GuestEraseActions {
  override fun onConfirm() = Unit

  override fun onDismiss() = Unit
}

private val confirming = GuestEraseUiState(isConfirming = true)
private val failure =
    TallybookSnackbarMessage(
        token = 1,
        revision = 0,
        message = "No pudimos borrar los datos de invitado. Inténtalo de nuevo.",
        duration = TallybookSnackbarDuration.Long,
        status = TallybookSnackbarStatus.Error,
    )

@Composable
private fun DialogPreview(
    state: GuestEraseUiState,
    dark: Boolean,
    message: TallybookSnackbarMessage? = null,
) {
  TallybookTheme(darkTheme = dark) {
    Box(modifier = Modifier.fillMaxSize()) {
      GuestEraseDialog(state, PreviewActions, message, onMessageDismissed = {})
    }
  }
}

@Preview
@Composable
internal fun GuestEraseDialogLightPreview() = DialogPreview(confirming, dark = false)

@Preview
@Composable
internal fun GuestEraseDialogDarkPreview() = DialogPreview(confirming, dark = true)

@Preview
@Composable
internal fun GuestEraseDialogBusyPreview() =
    DialogPreview(confirming.copy(isErasing = true), dark = false)

@Preview
@Composable
internal fun GuestEraseDialogFailedPreview() = DialogPreview(confirming, dark = false, failure)

@Preview
@Composable
internal fun GuestEraseDialogLargeTextPreview() {
  val density = LocalDensity.current
  CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
    DialogPreview(confirming, dark = false)
  }
}
