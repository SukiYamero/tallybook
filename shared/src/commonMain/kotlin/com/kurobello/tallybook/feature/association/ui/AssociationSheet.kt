package com.kurobello.tallybook.feature.association.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.ui.component.LastWhileVisible
import com.kurobello.tallybook.core.ui.component.TallybookModalBottomSheet
import com.kurobello.tallybook.core.ui.component.TallybookSheetTitle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.association.viewmodel.AssociationActions
import com.kurobello.tallybook.feature.association.viewmodel.AssociationEffect
import com.kurobello.tallybook.feature.association.viewmodel.AssociationSheet
import com.kurobello.tallybook.feature.association.viewmodel.AssociationUiState
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.association_claimed_body
import tallybook.shared.generated.resources.association_claimed_title
import tallybook.shared.generated.resources.association_count_categorias
import tallybook.shared.generated.resources.association_count_cuentas
import tallybook.shared.generated.resources.association_count_movimientos
import tallybook.shared.generated.resources.association_inspect_failed_body
import tallybook.shared.generated.resources.association_inspect_failed_title
import tallybook.shared.generated.resources.association_join_body
import tallybook.shared.generated.resources.association_join_title
import tallybook.shared.generated.resources.association_merge_body
import tallybook.shared.generated.resources.association_merge_title
import tallybook.shared.generated.resources.association_offer_body
import tallybook.shared.generated.resources.association_offer_title
import tallybook.shared.generated.resources.association_too_large_body
import tallybook.shared.generated.resources.association_too_large_title
import tallybook.shared.generated.resources.association_unreadable_body
import tallybook.shared.generated.resources.association_unreadable_title
import tallybook.shared.generated.resources.association_update_required_body
import tallybook.shared.generated.resources.association_update_required_title

/**
 * Draws the association question above the dataset session: it sits outside `key(sessionKey)` so
 * the move that replaces the session cannot dismiss it from under the person.
 */
@Composable
internal fun AssociationSheetHost(viewModel: AssociationViewModel) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val uriHandler = LocalUriHandler.current
  LaunchedEffect(viewModel, uriHandler) {
    viewModel.effects.collect { effect ->
      when (effect) {
        is AssociationEffect.OpenUri ->
            uriHandler.openFirstAvailable(effect.uri, effect.fallbackUri)
      }
    }
  }
  AssociationSheetHost(uiState, viewModel)
}

// A phone with no app that opens the link throws; the person can still reach the store themselves.
private fun UriHandler.openFirstAvailable(uri: String, fallbackUri: String?) {
  try {
    openUri(uri)
  } catch (_: IllegalArgumentException) {
    if (fallbackUri == null) return
    try {
      openUri(fallbackUri)
    } catch (_: IllegalArgumentException) {}
  }
}

@Composable
internal fun AssociationSheetHost(state: AssociationUiState, actions: AssociationActions) {
  // Keeps the last sheet while it animates out after the state behind it clears.
  val shown =
      remember { LastWhileVisible<AssociationSheet?>(null) }
          .resolve(state.isSheetVisible, state.sheet) ?: return
  TallybookModalBottomSheet(
      visible = state.isSheetVisible,
      paneTitle = sheetTitle(shown),
      onDismiss = actions::onDismiss,
  ) {
    AssociationSheetContent(sheet = shown, canConfirm = state.canConfirm, actions = actions)
  }
}

@Composable
internal fun AssociationSheetContent(
    sheet: AssociationSheet,
    canConfirm: Boolean,
    actions: AssociationActions,
    modifier: Modifier = Modifier,
) {
  Column(
      modifier =
          modifier
              .verticalScroll(rememberScrollState())
              .padding(
                  start = TallybookTheme.spacing.space20,
                  end = TallybookTheme.spacing.space20,
                  bottom = TallybookTheme.spacing.space16,
              ),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
  ) {
    TallybookSheetTitle(sheetTitle(sheet))
    TallybookText(
        text = sheetBody(sheet),
        color = TallybookTheme.colors.foreground.secondary,
        style = TallybookTheme.typography.body,
    )
    when (sheet) {
      is AssociationSheet.MergeGuest -> CountsSummary(sheet.counts)
      is AssociationSheet.Join -> CountsSummary(sheet.counts)
      is AssociationSheet.Offer,
      is AssociationSheet.UpdateRequired,
      AssociationSheet.Unreadable,
      AssociationSheet.TooLarge,
      AssociationSheet.GuestClaimedElsewhere,
      AssociationSheet.InspectFailed -> Unit
    }
    SheetActions(sheet, canConfirm, actions)
  }
}

@Composable
private fun sheetTitle(sheet: AssociationSheet): String =
    stringResource(
        when (sheet) {
          is AssociationSheet.Offer -> Res.string.association_offer_title
          is AssociationSheet.MergeGuest -> Res.string.association_merge_title
          is AssociationSheet.Join -> Res.string.association_join_title
          is AssociationSheet.UpdateRequired -> Res.string.association_update_required_title
          AssociationSheet.Unreadable -> Res.string.association_unreadable_title
          AssociationSheet.TooLarge -> Res.string.association_too_large_title
          AssociationSheet.GuestClaimedElsewhere -> Res.string.association_claimed_title
          AssociationSheet.InspectFailed -> Res.string.association_inspect_failed_title
        }
    )

@Composable
private fun sheetBody(sheet: AssociationSheet): String =
    when (sheet) {
      is AssociationSheet.Offer -> stringResource(Res.string.association_offer_body, sheet.email)
      is AssociationSheet.MergeGuest -> stringResource(Res.string.association_merge_body)
      is AssociationSheet.Join -> stringResource(Res.string.association_join_body, sheet.email)
      is AssociationSheet.UpdateRequired ->
          stringResource(Res.string.association_update_required_body)
      AssociationSheet.Unreadable -> stringResource(Res.string.association_unreadable_body)
      AssociationSheet.TooLarge -> stringResource(Res.string.association_too_large_body)
      AssociationSheet.GuestClaimedElsewhere -> stringResource(Res.string.association_claimed_body)
      AssociationSheet.InspectFailed -> stringResource(Res.string.association_inspect_failed_body)
    }

@Composable
private fun CountsSummary(counts: AssociationCounts) {
  Column(verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4)) {
    CountLine(Res.plurals.association_count_movimientos, counts.movimientos)
    CountLine(Res.plurals.association_count_cuentas, counts.cuentas)
    CountLine(Res.plurals.association_count_categorias, counts.categorias)
  }
}

@Composable
private fun CountLine(plural: PluralStringResource, count: Int) {
  if (count > 0) {
    TallybookText(
        text = pluralStringResource(plural, count, count),
        style = TallybookTheme.typography.bodyEmphasis,
    )
  }
}
