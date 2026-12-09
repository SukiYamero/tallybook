package com.kurobello.tallybook.feature.association.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.association.viewmodel.AssociationActions
import com.kurobello.tallybook.feature.association.viewmodel.AssociationSheet
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.association_join_confirm
import tallybook.shared.generated.resources.association_not_now
import tallybook.shared.generated.resources.association_offer_confirm
import tallybook.shared.generated.resources.association_understood
import tallybook.shared.generated.resources.close
import tallybook.shared.generated.resources.profile_backup_update_action
import tallybook.shared.generated.resources.retry

@Composable
internal fun SheetActions(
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
      is AssociationSheet.Join -> {
        SheetPrimaryAction(
            label = stringResource(Res.string.association_join_confirm),
            enabled = canConfirm,
            onClick = actions::onConfirm,
        )
        NotNowAction(actions)
      }
      is AssociationSheet.UpdateRequired -> {
        if (sheet.canOpenStore) {
          SheetPrimaryAction(
              label = stringResource(Res.string.profile_backup_update_action),
              enabled = true,
              onClick = actions::onOpenStore,
          )
        }
        CloseAction(actions)
      }
      AssociationSheet.Unreadable -> {
        SheetPrimaryAction(
            label = stringResource(Res.string.retry),
            enabled = true,
            onClick = actions::onRetry,
        )
        CloseAction(actions)
      }
      AssociationSheet.InspectFailed -> {
        SheetPrimaryAction(
            label = stringResource(Res.string.retry),
            enabled = true,
            onClick = actions::onRetry,
        )
        NotNowAction(actions)
      }
      AssociationSheet.TooLarge,
      AssociationSheet.GuestClaimedElsewhere ->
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
private fun CloseAction(actions: AssociationActions) {
  TallybookTextButton(onClick = actions::onDismiss, modifier = Modifier.fillMaxWidth()) {
    TallybookText(text = stringResource(Res.string.close))
  }
}

@Composable
private fun NotNowAction(actions: AssociationActions) {
  TallybookTextButton(onClick = actions::onDismiss, modifier = Modifier.fillMaxWidth()) {
    TallybookText(text = stringResource(Res.string.association_not_now))
  }
}
