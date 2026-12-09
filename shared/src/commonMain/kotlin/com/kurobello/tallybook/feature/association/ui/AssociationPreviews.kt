@file:Suppress("TooManyFunctions") // One preview per sheet and transition state.

package com.kurobello.tallybook.feature.association.ui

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
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.ui.dataset.DatasetTransitionHost
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.association.viewmodel.AssociationActions
import com.kurobello.tallybook.feature.association.viewmodel.AssociationSheet

private val previewOffer = AssociationSheet.Offer("person@example.com")
private val previewMerge =
    AssociationSheet.MergeGuest(AssociationCounts(movimientos = 12, cuentas = 1, categorias = 3))
private val previewJoin =
    AssociationSheet.Join(
        "person@example.com",
        AssociationCounts(movimientos = 12, cuentas = 1, categorias = 3),
    )
private val PREVIEW_HOST_HEIGHT = 480.dp

private object PreviewAssociationActions : AssociationActions {
  override fun onConfirm() = Unit

  override fun onDismiss() = Unit

  override fun onRetry() = Unit

  override fun onOpenStore() = Unit
}

@Preview @Composable internal fun AssociationOfferPreview() = SheetPreview(previewOffer)

@Preview @Composable internal fun AssociationMergePreview() = SheetPreview(previewMerge)

@Preview @Composable internal fun AssociationJoinPreview() = SheetPreview(previewJoin)

@Preview
@Composable
internal fun AssociationUpdateRequiredPreview() =
    SheetPreview(AssociationSheet.UpdateRequired(canOpenStore = true))

@Preview
@Composable
internal fun AssociationUnreadablePreview() = SheetPreview(AssociationSheet.Unreadable)

@Preview
@Composable
internal fun AssociationJoinWorkingPreview() =
    TransitionPreview(TransitionState.Working(TransitionKind.AssociationJoin))

@Preview
@Composable
internal fun AssociationJoinFailedPreview() =
    TransitionPreview(TransitionState.Failed(TransitionKind.AssociationJoin) {})

@Preview
@Composable
internal fun AssociationTooLargePreview() = SheetPreview(AssociationSheet.TooLarge)

@Preview
@Composable
internal fun AssociationGuestClaimedPreview() = SheetPreview(AssociationSheet.GuestClaimedElsewhere)

@Preview
@Composable
internal fun AssociationInspectFailedPreview() = SheetPreview(AssociationSheet.InspectFailed)

@Preview
@Composable
internal fun AssociationMoveWorkingPreview() =
    TransitionPreview(TransitionState.Working(TransitionKind.AssociationMove))

@Preview
@Composable
internal fun AssociationMoveFailedPreview() =
    TransitionPreview(TransitionState.Failed(TransitionKind.AssociationMove) {})

@Composable
private fun SheetPreview(sheet: AssociationSheet) = LightAndDark {
  Box(Modifier.background(TallybookTheme.colors.surface.card)) {
    AssociationSheetContent(
        sheet = sheet,
        canConfirm = true,
        actions = PreviewAssociationActions,
    )
  }
}

@Composable
private fun TransitionPreview(state: TransitionState) = LightAndDark {
  DatasetTransitionHost(
      state = state,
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
