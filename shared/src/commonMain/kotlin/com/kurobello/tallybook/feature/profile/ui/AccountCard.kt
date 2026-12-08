package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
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
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_account_google_body
import tallybook.shared.generated.resources.profile_account_google_title
import tallybook.shared.generated.resources.profile_account_guest_body
import tallybook.shared.generated.resources.profile_account_link
import tallybook.shared.generated.resources.profile_account_sign_out
import tallybook.shared.generated.resources.profile_account_sign_out_error
import tallybook.shared.generated.resources.profile_account_signing_out
import tallybook.shared.generated.resources.profile_local_body

@Composable
internal fun AccountCard(
    account: ProfileAccount,
    onLink: () -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
  TallybookSurface(modifier = modifier.fillMaxWidth()) {
    Column(
        modifier = Modifier.padding(TallybookTheme.spacing.space16),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
    ) {
      when (account) {
        ProfileAccount.Loading -> AccountSummary(guest = true, title = null, body = localBody())
        is ProfileAccount.Guest -> GuestAccount(account, onLink)
        is ProfileAccount.Google -> GoogleAccount(account, onSignOut)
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
private fun GoogleAccount(account: ProfileAccount.Google, onSignOut: () -> Unit) {
  AccountSummary(
      guest = false,
      title = stringResource(Res.string.profile_account_google_title),
      body = stringResource(Res.string.profile_account_google_body, account.email),
  )
  if (account.signOutFailed) {
    TallybookFieldMessageContent(
        TallybookFieldMessage.Error(stringResource(Res.string.profile_account_sign_out_error))
    )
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

@Composable
private fun AccountSummary(guest: Boolean, title: String?, body: String) {
  Row(
      modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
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
