package com.kurobello.tallybook.feature.association.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.ui.component.LastWhileVisible
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookModalBottomSheet
import com.kurobello.tallybook.core.ui.component.TallybookSheetTitle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.association.viewmodel.AssociationActions
import com.kurobello.tallybook.feature.association.viewmodel.AssociationSheet
import com.kurobello.tallybook.feature.association.viewmodel.AssociationUiState
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.association_backups_found_body
import tallybook.shared.generated.resources.association_backups_found_title
import tallybook.shared.generated.resources.association_count_categorias
import tallybook.shared.generated.resources.association_count_cuentas
import tallybook.shared.generated.resources.association_count_movimientos
import tallybook.shared.generated.resources.association_inspect_failed_body
import tallybook.shared.generated.resources.association_inspect_failed_title
import tallybook.shared.generated.resources.association_merge_body
import tallybook.shared.generated.resources.association_merge_title
import tallybook.shared.generated.resources.association_not_now
import tallybook.shared.generated.resources.association_offer_body
import tallybook.shared.generated.resources.association_offer_confirm
import tallybook.shared.generated.resources.association_offer_title
import tallybook.shared.generated.resources.association_too_large_body
import tallybook.shared.generated.resources.association_too_large_title
import tallybook.shared.generated.resources.association_understood
import tallybook.shared.generated.resources.retry

/**
 * Draws the association question above the dataset session: it sits outside `key(sessionKey)` so
 * the move that replaces the session cannot dismiss it from under the person.
 */
@Composable
internal fun AssociationSheetHost(viewModel: AssociationViewModel) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  AssociationSheetHost(uiState, viewModel)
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
    if (sheet is AssociationSheet.MergeGuest) CountsSummary(sheet.counts)
    SheetActions(sheet, canConfirm, actions)
  }
}

@Composable
private fun sheetTitle(sheet: AssociationSheet): String =
    stringResource(
        when (sheet) {
          is AssociationSheet.Offer -> Res.string.association_offer_title
          is AssociationSheet.MergeGuest -> Res.string.association_merge_title
          AssociationSheet.BackupsFound -> Res.string.association_backups_found_title
          AssociationSheet.TooLarge -> Res.string.association_too_large_title
          AssociationSheet.InspectFailed -> Res.string.association_inspect_failed_title
        }
    )

@Composable
private fun sheetBody(sheet: AssociationSheet): String =
    when (sheet) {
      is AssociationSheet.Offer -> stringResource(Res.string.association_offer_body, sheet.email)
      is AssociationSheet.MergeGuest -> stringResource(Res.string.association_merge_body)
      AssociationSheet.BackupsFound -> stringResource(Res.string.association_backups_found_body)
      AssociationSheet.TooLarge -> stringResource(Res.string.association_too_large_body)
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

@Composable
private fun SheetActions(
    sheet: AssociationSheet,
    canConfirm: Boolean,
    actions: AssociationActions,
) {
  Column(
      modifier = Modifier.fillMaxWidth().padding(top = TallybookTheme.spacing.space8),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
  ) {
    when (sheet) {
      is AssociationSheet.Offer,
      is AssociationSheet.MergeGuest -> {
        SheetPrimaryAction(
            label = stringResource(Res.string.association_offer_confirm),
            enabled = canConfirm,
            onClick = actions::onConfirm,
        )
        NotNowAction(actions)
      }
      AssociationSheet.InspectFailed -> {
        SheetPrimaryAction(
            label = stringResource(Res.string.retry),
            enabled = true,
            onClick = actions::onRetry,
        )
        NotNowAction(actions)
      }
      AssociationSheet.BackupsFound,
      AssociationSheet.TooLarge ->
          SheetPrimaryAction(
              label = stringResource(Res.string.association_understood),
              enabled = true,
              onClick = actions::onDismiss,
          )
    }
  }
}

@Composable
private fun SheetPrimaryAction(label: String, enabled: Boolean, onClick: () -> Unit) {
  TallybookButton(onClick = onClick, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
    TallybookText(text = label)
  }
}

@Composable
private fun NotNowAction(actions: AssociationActions) {
  TallybookTextButton(onClick = actions::onDismiss, modifier = Modifier.fillMaxWidth()) {
    TallybookText(text = stringResource(Res.string.association_not_now))
  }
}
