package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingErase
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_pending_sign_in
import tallybook.shared.generated.resources.erasure_profile_action
import tallybook.shared.generated.resources.erasure_profile_pending
import tallybook.shared.generated.resources.retry

/** How the person finishes an unfinished erasure from Profile. */
internal enum class PendingEraseAction(val label: StringResource) {
  /** The linked account owns the erasure: authenticate and resume it. */
  Retry(Res.string.retry),

  /** Another account does: the sign-in with that account is what finishes it. */
  SignIn(Res.string.erasure_pending_sign_in),
}

@Immutable internal class PendingEraseEntry(val action: PendingEraseAction, val onClick: () -> Unit)

/** The erase entry belongs to the linked Google card; a guest or a loading card has none. */
internal fun ProfileAccount.offersGoogleErase(): Boolean = this is ProfileAccount.Google

/**
 * The unfinished erasure Profile reports: the linked account's, or the one that blocks the dataset
 * that would open. An erasure of another account while a different one works is the sheet's alone.
 */
internal fun pendingEraseAction(pending: List<PendingErase>): PendingEraseAction? =
    pending
        .firstOrNull { it.ownerSignedIn || it.isActiveSelection }
        ?.let { if (it.ownerSignedIn) PendingEraseAction.Retry else PendingEraseAction.SignIn }

@Composable
internal fun GoogleEraseButton(onClick: () -> Unit) {
  TallybookTextButton(onClick = onClick) {
    TallybookText(
        stringResource(Res.string.erasure_profile_action),
        color = TallybookTheme.colors.status.danger.base,
    )
  }
}

@Composable
internal fun PendingEraseCard(entry: PendingEraseEntry) {
  TallybookSurface(modifier = Modifier.fillMaxWidth()) {
    Column(
        modifier = Modifier.padding(TallybookTheme.spacing.space16),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
    ) {
      TallybookText(
          stringResource(Res.string.erasure_profile_pending),
          modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
          style = TallybookTheme.typography.bodySmall,
      )
      TallybookTextButton(onClick = entry.onClick) {
        TallybookText(stringResource(entry.action.label))
      }
    }
  }
}
