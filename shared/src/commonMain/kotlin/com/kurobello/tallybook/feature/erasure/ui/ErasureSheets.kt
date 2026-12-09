package com.kurobello.tallybook.feature.erasure.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.kurobello.tallybook.core.ui.component.TallybookBusyButton
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookSheetTitle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingErase
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.close
import tallybook.shared.generated.resources.erasure_done_message
import tallybook.shared.generated.resources.erasure_done_open_permissions
import tallybook.shared.generated.resources.erasure_done_permission_note
import tallybook.shared.generated.resources.erasure_done_title
import tallybook.shared.generated.resources.erasure_explain_continue
import tallybook.shared.generated.resources.erasure_explain_deletes
import tallybook.shared.generated.resources.erasure_explain_deletes_no_email
import tallybook.shared.generated.resources.erasure_explain_other_phones
import tallybook.shared.generated.resources.erasure_explain_shared_files
import tallybook.shared.generated.resources.erasure_explain_title
import tallybook.shared.generated.resources.erasure_explain_untouched
import tallybook.shared.generated.resources.erasure_pending_body
import tallybook.shared.generated.resources.erasure_pending_not_now
import tallybook.shared.generated.resources.erasure_pending_other_body
import tallybook.shared.generated.resources.erasure_pending_sign_in
import tallybook.shared.generated.resources.erasure_pending_title
import tallybook.shared.generated.resources.retry
import tallybook.shared.generated.resources.sync_backups_missing_title

@Composable
private fun SheetColumn(content: @Composable ColumnScope.() -> Unit) {
  Column(
      modifier =
          Modifier.verticalScroll(rememberScrollState())
              .padding(
                  start = TallybookTheme.spacing.space20,
                  end = TallybookTheme.spacing.space20,
                  bottom = TallybookTheme.spacing.space16,
              ),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
      content = content,
  )
}

@Composable
private fun Body(text: String, modifier: Modifier = Modifier) {
  TallybookText(
      text = text,
      modifier = modifier,
      color = TallybookTheme.colors.foreground.secondary,
      style = TallybookTheme.typography.body,
  )
}

/**
 * The facts the person decides on; the lines that depend on what the preflight read are optional.
 */
@Composable
internal fun ExplainSheetContent(explain: ErasureStep.Explain, actions: ErasureActions) {
  SheetColumn {
    TallybookSheetTitle(stringResource(Res.string.erasure_explain_title))
    if (explain.owner != null) ExplainFacts(explain)
    explain.block?.let { Body(stringResource(blockCopy.getValue(it))) }
    TallybookButton(
        onClick = actions::continueToFinal,
        modifier = Modifier.fillMaxWidth(),
        enabled = explain.canContinue,
    ) {
      TallybookText(stringResource(Res.string.erasure_explain_continue))
    }
    TallybookTextButton(onClick = actions::cancel, modifier = Modifier.fillMaxWidth()) {
      TallybookText(stringResource(Res.string.cancel))
    }
  }
}

@Composable
private fun ExplainFacts(explain: ErasureStep.Explain) {
  val email = explain.email
  Body(
      if (email == null) stringResource(Res.string.erasure_explain_deletes_no_email)
      else stringResource(Res.string.erasure_explain_deletes, email)
  )
  Body(otherPhonesText())
  Body(stringResource(Res.string.erasure_explain_untouched))
  explain.facts.factLines().forEach { Body(stringResource(it)) }
  Body(stringResource(Res.string.erasure_explain_shared_files))
}

// The quoted title is the one the other phones show, so it is read from there instead of retyped.
@Composable
private fun otherPhonesText(): String =
    stringResource(
        Res.string.erasure_explain_other_phones,
        stringResource(Res.string.sync_backups_missing_title),
    )

@Composable
internal fun CompletionSheetContent(onOpenPermissions: () -> Unit, onClose: () -> Unit) {
  SheetColumn {
    TallybookSheetTitle(stringResource(Res.string.erasure_done_title))
    Body(
        text =
            stringResource(
                Res.string.erasure_done_message,
                stringResource(Res.string.sync_backups_missing_title),
            ),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    Body(stringResource(Res.string.erasure_done_permission_note))
    TallybookButton(onClick = onOpenPermissions, modifier = Modifier.fillMaxWidth()) {
      TallybookText(stringResource(Res.string.erasure_done_open_permissions))
    }
    TallybookTextButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
      TallybookText(stringResource(Res.string.close))
    }
  }
}

/** [busy]: the owner is authenticating for the retry, so nothing else can be tapped. */
@Composable
internal fun PendingSheetContent(entry: PendingErase, busy: Boolean, actions: ErasureActions) {
  SheetColumn {
    TallybookSheetTitle(stringResource(Res.string.erasure_pending_title))
    Body(
        stringResource(
            if (entry.ownerSignedIn) Res.string.erasure_pending_body
            else Res.string.erasure_pending_other_body
        )
    )
    if (entry.ownerSignedIn) {
      TallybookBusyButton(
          onClick = actions::retry,
          busy = busy,
          modifier = Modifier.fillMaxWidth(),
      ) {
        TallybookText(stringResource(Res.string.retry))
      }
    } else {
      TallybookButton(
          onClick = actions::signInAsOwner,
          modifier = Modifier.fillMaxWidth(),
          enabled = !busy,
      ) {
        TallybookText(stringResource(Res.string.erasure_pending_sign_in))
      }
    }
    TallybookTextButton(
        onClick = actions::notNow,
        modifier = Modifier.fillMaxWidth(),
        enabled = !busy,
    ) {
      TallybookText(stringResource(Res.string.erasure_pending_not_now))
    }
  }
}
