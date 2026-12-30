package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.ui.component.TallybookNoticeDialog
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep

private const val LARGE_FONT_SCALE = 2f
private val OWNER = Dataset.Google(DatasetId.random(), "preview-subject")

private object PreviewActions : ErasureActions {
  override fun continueToFinal() = Unit

  override fun cancel() = Unit

  override fun confirm() = Unit

  override fun retryResume() = Unit
}

private val failure =
    TallybookSnackbarMessage(
        token = 1,
        revision = 0,
        message = "No pudimos terminar de borrar tus datos. Inténtalo de nuevo.",
        duration = TallybookSnackbarDuration.Long,
        status = TallybookSnackbarStatus.Error,
    )

@Composable
private fun DialogPreview(
    step: ErasureStep,
    dark: Boolean,
    message: TallybookSnackbarMessage? = null,
    largeText: Boolean = false,
) {
  val density = LocalDensity.current
  CompositionLocalProvider(
      LocalDensity provides
          Density(density.density, fontScale = if (largeText) LARGE_FONT_SCALE else 1f)
  ) {
    TallybookTheme(darkTheme = dark) {
      Box(modifier = Modifier.fillMaxSize()) {
        ErasureDialogs(
            step = step,
            actions = PreviewActions,
            message = message,
            onMessageDismissed = {},
            onMessageAction = {},
        )
      }
    }
  }
}

@Preview
@Composable
internal fun ErasureFirstQuestionLightPreview() =
    DialogPreview(ErasureStep.ConfirmFirst(OWNER), dark = false)

@Preview
@Composable
internal fun ErasureFirstQuestionDarkPreview() =
    DialogPreview(ErasureStep.ConfirmFirst(OWNER), dark = true)

@Preview
@Composable
internal fun ErasureFirstQuestionLargeTextPreview() =
    DialogPreview(ErasureStep.ConfirmFirst(OWNER), dark = false, largeText = true)

@Preview
@Composable
internal fun ErasureFinalQuestionLightPreview() =
    DialogPreview(ErasureStep.ConfirmFinal(OWNER), dark = false)

@Preview
@Composable
internal fun ErasureFinalQuestionDarkPreview() =
    DialogPreview(ErasureStep.ConfirmFinal(OWNER), dark = true)

@Preview
@Composable
internal fun ErasureFinalQuestionBusyPreview() = DialogPreview(ErasureStep.Running, dark = false)

@Preview
@Composable
internal fun ErasureFinalQuestionFailedPreview() =
    DialogPreview(ErasureStep.ConfirmFinal(OWNER), dark = false, message = failure)

@Preview
@Composable
internal fun ErasureFinalQuestionLargeTextPreview() =
    DialogPreview(ErasureStep.ConfirmFinal(OWNER), dark = false, largeText = true)

@Preview
@Composable
internal fun NoticeDialogPreview() {
  TallybookTheme {
    Box(modifier = Modifier.fillMaxSize()) {
      TallybookNoticeDialog(
          visible = true,
          title = "Tus datos fueron borrados",
          message = "Terminamos de borrar tus datos de este teléfono y de tu Google Drive.",
          buttonLabel = "Entendido",
          onConfirm = {},
      )
    }
  }
}
