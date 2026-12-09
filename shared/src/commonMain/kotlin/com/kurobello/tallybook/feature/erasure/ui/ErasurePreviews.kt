package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureBlock
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureUiState
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingErase

private val PREVIEW_HEIGHT = 560.dp
private const val LARGE_FONT_SCALE = 2f
private val OWNER = Dataset.Google(DatasetId.random(), "preview-subject")

private object PreviewActions : ErasureActions {
  override fun start() = Unit

  override fun continueToFinal() = Unit

  override fun cancel() = Unit

  override fun confirm() = Unit

  override fun dismissResult() = Unit

  override fun retry() = Unit

  override fun signInAsOwner() = Unit

  override fun notNow() = Unit
}

private val everything =
    ErasureStep.Explain(
        owner = OWNER,
        facts = RetainedFacts(hasProtectedCopy = true, guestCopy = GuestCopyState.Diverged),
        block = null,
        email = "ana@example.com",
    )
private val offline = ErasureStep.Explain(owner = null, facts = null, block = ErasureBlock.Offline)
private val ownPending = PendingErase(OWNER, ownerSignedIn = true, isActiveSelection = true)
private val otherPending = PendingErase(OWNER, ownerSignedIn = false, isActiveSelection = false)

@Composable
private fun LightAndDark(largeText: Boolean = false, content: @Composable () -> Unit) {
  val density = LocalDensity.current
  CompositionLocalProvider(
      LocalDensity provides
          Density(density.density, fontScale = if (largeText) LARGE_FONT_SCALE else 1f)
  ) {
    Column {
      listOf(false, true).forEach { dark ->
        TallybookTheme(darkTheme = dark) {
          Box(Modifier.height(PREVIEW_HEIGHT).background(TallybookTheme.colors.surface.card)) {
            content()
          }
        }
      }
    }
  }
}

@Preview
@Composable
internal fun ErasureExplainPreview() = LightAndDark {
  ExplainSheetContent(everything, PreviewActions)
}

@Preview
@Composable
internal fun ErasureExplainOfflinePreview() = LightAndDark {
  ExplainSheetContent(offline, PreviewActions)
}

@Preview
@Composable
internal fun ErasureExplainLargeTextPreview() =
    LightAndDark(largeText = true) { ExplainSheetContent(everything, PreviewActions) }

@Preview
@Composable
internal fun ErasureCompletionPreview() = LightAndDark {
  CompletionSheetContent(onOpenPermissions = {}, onClose = {})
}

@Preview
@Composable
internal fun ErasurePendingPreview() = LightAndDark {
  PendingSheetContent(ownPending, busy = false, actions = PreviewActions)
}

@Preview
@Composable
internal fun ErasurePendingBusyPreview() = LightAndDark {
  PendingSheetContent(ownPending, busy = true, actions = PreviewActions)
}

@Preview
@Composable
internal fun ErasurePendingOtherAccountPreview() = LightAndDark {
  PendingSheetContent(otherPending, busy = false, actions = PreviewActions)
}

@Preview
@Composable
internal fun ErasureFinalQuestionPreview() = LightAndDark {
  Box(Modifier.fillMaxSize()) {
    ErasureSheetHost(
        state = ErasureUiState(ErasureStep.ConfirmFinal(everything)),
        actions = PreviewActions,
        onOpenPermissions = {},
    )
  }
}
