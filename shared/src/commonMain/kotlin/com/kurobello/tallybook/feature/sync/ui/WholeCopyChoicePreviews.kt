@file:Suppress("MagicNumber", "TooManyFunctions") // Fixed sample data, one preview per step.

package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.ui.component.TallybookButtonDefaults
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialog
import com.kurobello.tallybook.core.ui.component.TallybookConfirmationDialogCopy
import com.kurobello.tallybook.core.ui.dataset.DatasetTransitionHost
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.sync.viewmodel.ChoiceProblem
import com.kurobello.tallybook.feature.sync.viewmodel.CopyAge
import com.kurobello.tallybook.feature.sync.viewmodel.CopyCard
import com.kurobello.tallybook.feature.sync.viewmodel.CopyComparison
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceActions
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyStep
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.choice_confirm_body
import tallybook.shared.generated.resources.choice_confirm_title
import tallybook.shared.generated.resources.choice_use_drive

private val PREVIEW_HEIGHT = 640.dp

private object PreviewWholeCopyChoiceActions : WholeCopyChoiceActions {
  override fun onKeepThisPhone() = Unit

  override fun onAskUseDrive() = Unit

  override fun onConfirmUseDrive() = Unit

  override fun onCancelUseDrive() = Unit

  override fun onRetry() = Unit

  override fun onNotNow() = Unit
}

private val thisPhoneCard =
    CopyCard(
        age = CopyAge.JustNow,
        device = null,
        counts = AssociationCounts(movimientos = 1_248, cuentas = 4, categorias = 18),
        currencies = listOf("COP", "USD"),
    )

private val driveCard =
    CopyCard(
        age = CopyAge.Hours(3),
        device = "····ab12",
        counts = AssociationCounts(movimientos = 1_210, cuentas = 4, categorias = 17),
        currencies = listOf("COP"),
    )

private val bothCopies = CopyComparison(thisPhone = thisPhoneCard, drive = driveCard)
private val onlyThisPhone = CopyComparison(thisPhone = thisPhoneCard, drive = null)

@Preview @Composable internal fun WholeCopyLoadingPreview() = SheetPreview(WholeCopyStep.Loading)

@Preview
@Composable
internal fun WholeCopyComparePreview() = SheetPreview(WholeCopyStep.Compare(bothCopies))

@Preview
@Composable
internal fun WholeCopyCompareLargeTextPreview() {
  val density = LocalDensity.current
  CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
    SheetPreview(WholeCopyStep.Compare(bothCopies))
  }
}

@Preview
@Composable
internal fun WholeCopyNoDriveCopyPreview() = SheetPreview(WholeCopyStep.Compare(onlyThisPhone))

@Preview
@Composable
internal fun WholeCopyCannotProtectPreview() =
    SheetPreview(WholeCopyStep.Problem(ChoiceProblem.CannotProtect))

@Preview
@Composable
internal fun WholeCopyDriveUnreadablePreview() =
    SheetPreview(WholeCopyStep.Problem(ChoiceProblem.DriveUnreadable))

@Preview
@Composable
internal fun WholeCopyFailedPreview() = SheetPreview(WholeCopyStep.Problem(ChoiceProblem.Failed))

@Preview
@Composable
internal fun WholeCopyUnavailablePreview() =
    SheetPreview(WholeCopyStep.Problem(ChoiceProblem.Unavailable))

@Preview
@Composable
internal fun WholeCopyConfirmDrivePreview() = LightAndDark {
  Box(Modifier.background(TallybookTheme.colors.surface.card)) {
    WholeCopyChoiceContent(
        step = WholeCopyStep.ConfirmDrive(bothCopies),
        actions = PreviewWholeCopyChoiceActions,
    )
  }
  TallybookConfirmationDialog(
      visible = true,
      copy =
          TallybookConfirmationDialogCopy(
              title = stringResource(Res.string.choice_confirm_title),
              message = stringResource(Res.string.choice_confirm_body),
              confirmLabel = stringResource(Res.string.choice_use_drive),
              dismissLabel = stringResource(Res.string.cancel),
          ),
      onConfirm = {},
      onDismiss = {},
      confirmColors = TallybookButtonDefaults.destructiveColors(),
  )
}

@Preview
@Composable
internal fun WholeCopyWorkingPreview() =
    TransitionPreview(TransitionState.Working(TransitionKind.WholeCopyReplace))

@Preview
@Composable
internal fun WholeCopyFailedTransitionPreview() =
    TransitionPreview(TransitionState.Failed(TransitionKind.WholeCopyReplace) {})

@Composable
private fun SheetPreview(step: WholeCopyStep) = LightAndDark {
  Box(Modifier.background(TallybookTheme.colors.surface.card)) {
    WholeCopyChoiceContent(step = step, actions = PreviewWholeCopyChoiceActions)
  }
}

@Composable
private fun TransitionPreview(state: TransitionState) = LightAndDark {
  DatasetTransitionHost(
      state = state,
      onSignOut = {},
      onRetrySelection = {},
      content = { Box(Modifier.fillMaxWidth().height(PREVIEW_HEIGHT)) },
  )
}

@Composable
private fun LightAndDark(content: @Composable () -> Unit) {
  Column {
    TallybookTheme(darkTheme = false) { Box(Modifier.height(PREVIEW_HEIGHT)) { content() } }
    TallybookTheme(darkTheme = true) { Box(Modifier.height(PREVIEW_HEIGHT)) { content() } }
  }
}
