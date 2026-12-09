package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.composables.icons.lucide.Cloud
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Smartphone
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessage
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessageContent
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.onboarding.ui.googleAccessErrorText
import com.kurobello.tallybook.feature.profile.viewmodel.BackupAction
import com.kurobello.tallybook.feature.profile.viewmodel.BackupActions
import com.kurobello.tallybook.feature.profile.viewmodel.BackupLine
import com.kurobello.tallybook.feature.profile.viewmodel.LocalAccessSetting
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileBackup
import kotlin.time.Instant
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_account_entry_association
import tallybook.shared.generated.resources.profile_account_google_body
import tallybook.shared.generated.resources.profile_account_google_local_body
import tallybook.shared.generated.resources.profile_account_google_title
import tallybook.shared.generated.resources.profile_account_guest_body
import tallybook.shared.generated.resources.profile_account_link
import tallybook.shared.generated.resources.profile_account_sign_in
import tallybook.shared.generated.resources.profile_account_sign_out
import tallybook.shared.generated.resources.profile_account_sign_out_error
import tallybook.shared.generated.resources.profile_account_signed_out_body
import tallybook.shared.generated.resources.profile_account_signing_out
import tallybook.shared.generated.resources.profile_backup_action_reconnecting
import tallybook.shared.generated.resources.profile_local_body

@Composable
@Suppress("LongParameterList")
internal fun AccountCard(
    account: ProfileAccount,
    backup: ProfileBackup,
    localAccess: LocalAccessSetting,
    now: Instant,
    entries: AccountEntries,
    backupActions: BackupActions,
    onLink: () -> Unit,
    onSignOut: () -> Unit,
    onLocalAccessChanged: (Boolean) -> Unit,
    onRetryLocalAccess: () -> Unit,
    modifier: Modifier = Modifier,
) {
  val localAccessRow: @Composable () -> Unit = {
    LocalAccessRow(localAccess, onLocalAccessChanged, onRetryLocalAccess)
  }
  TallybookSurface(modifier = modifier.fillMaxWidth()) {
    Column(
        modifier = Modifier.padding(TallybookTheme.spacing.space16),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
    ) {
      when (account) {
        ProfileAccount.Loading -> AccountSummary(guest = true, title = null, body = localBody())
        is ProfileAccount.Guest -> GuestAccount(account, onLink)
        is ProfileAccount.Google ->
            GoogleAccount(
                account,
                backup,
                now,
                entries,
                backupActions,
                onSignOut,
                localAccessRow,
            )
        is ProfileAccount.SignedOut -> SignedOutAccount(account, onLink, localAccessRow)
      }
    }
  }
}

@Composable private fun localBody(): String = stringResource(Res.string.profile_local_body)

@Composable
private fun GuestAccount(account: ProfileAccount.Guest, onLink: () -> Unit) {
  if (!account.canLink) {
    AccountSummary(guest = true, title = null, body = localBody())
    return
  }
  AccountSummary(
      guest = true,
      title = null,
      body = stringResource(Res.string.profile_account_guest_body),
  )
  TallybookTextButton(onClick = onLink) {
    TallybookText(stringResource(Res.string.profile_account_link))
  }
}

@Composable
@Suppress("LongParameterList")
private fun GoogleAccount(
    account: ProfileAccount.Google,
    backup: ProfileBackup,
    now: Instant,
    entries: AccountEntries,
    backupActions: BackupActions,
    onSignOut: () -> Unit,
    localAccessRow: @Composable () -> Unit,
) {
  val line = backup.line
  AccountSummary(
      guest = false,
      title = stringResource(Res.string.profile_account_google_title),
      body =
          stringResource(
              if (line == null) Res.string.profile_account_google_local_body
              else Res.string.profile_account_google_body,
              account.email,
          ),
  )
  if (line != null) BackupStatusLine(line, backup, now)
  backup.reconnectError?.let {
    TallybookFieldMessageContent(TallybookFieldMessage.Error(googleAccessErrorText(it)))
  }
  if (account.signOutFailed) {
    TallybookFieldMessageContent(
        TallybookFieldMessage.Error(stringResource(Res.string.profile_account_sign_out_error))
    )
  }
  localAccessRow()
  FlowRow(horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8)) {
    line?.actions?.forEach { BackupActionButton(it, backup, entries, backupActions) }
    entries.association?.let { open ->
      TallybookTextButton(onClick = open) {
        TallybookText(stringResource(Res.string.profile_account_entry_association))
      }
    }
    TallybookTextButton(onClick = onSignOut, enabled = !account.isSigningOut) {
      TallybookText(
          stringResource(
              if (account.isSigningOut) Res.string.profile_account_signing_out
              else Res.string.profile_account_sign_out
          )
      )
    }
  }
}

@Composable
private fun SignedOutAccount(
    account: ProfileAccount.SignedOut,
    onSignIn: () -> Unit,
    localAccessRow: @Composable () -> Unit,
) {
  AccountSummary(
      guest = false,
      title = stringResource(Res.string.profile_account_google_title),
      body = stringResource(Res.string.profile_account_signed_out_body),
      announceChanges = true,
  )
  localAccessRow()
  if (account.canSignIn) {
    TallybookTextButton(onClick = onSignIn) {
      TallybookText(stringResource(Res.string.profile_account_sign_in))
    }
  }
}

@Composable
private fun BackupStatusLine(line: BackupLine, backup: ProfileBackup, now: Instant) {
  TallybookText(
      backupMessageText(line, backup.lastBackupAt, now),
      modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
      color =
          if (line.message.needsAttention) TallybookTheme.colors.foreground.primary
          else TallybookTheme.colors.foreground.secondary,
      style = TallybookTheme.typography.bodySmall,
  )
}

@Composable
private fun BackupActionButton(
    action: BackupAction,
    backup: ProfileBackup,
    entries: AccountEntries,
    actions: BackupActions,
) {
  val onClick =
      when (action) {
        BackupAction.BACK_UP_NOW,
        BackupAction.RETRY -> actions::onBackUpNow
        BackupAction.RECONNECT -> actions::onReconnect
        BackupAction.FREE_UP_SPACE -> actions::onFreeUpSpace
        BackupAction.OPEN_STORE -> actions::onOpenStore
        BackupAction.SHOW_BACKUPS_MISSING -> entries.backupsMissing ?: return
        BackupAction.SHOW_CHOICE -> entries.choice ?: return
      }
  val label =
      if (action == BackupAction.RECONNECT && backup.isReconnecting) {
        Res.string.profile_backup_action_reconnecting
      } else {
        backupActionLabels.getValue(action)
      }
  TallybookTextButton(onClick = onClick, enabled = backup.isEnabled(action)) {
    TallybookText(stringResource(label))
  }
}

@Composable
internal fun AccountSummary(
    guest: Boolean,
    title: String?,
    body: String,
    announceChanges: Boolean = false,
) {
  Row(
      modifier =
          Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            if (announceChanges) liveRegion = LiveRegionMode.Polite
          },
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Image(
        imageVector = if (guest) Lucide.Smartphone else Lucide.Cloud,
        contentDescription = null,
        modifier = Modifier.size(TallybookTheme.dimensions.iconLarge),
        colorFilter = ColorFilter.tint(TallybookTheme.colors.brand.primary),
    )
    Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
    ) {
      if (title != null) TallybookText(title, style = TallybookTheme.typography.bodyEmphasis)
      TallybookText(
          body,
          color = TallybookTheme.colors.foreground.secondary,
          style = TallybookTheme.typography.bodySmall,
      )
    }
  }
}
