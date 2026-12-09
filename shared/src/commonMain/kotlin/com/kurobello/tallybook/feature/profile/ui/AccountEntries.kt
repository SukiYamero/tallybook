package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.feature.association.ui.LocalAssociationOfferEntry
import com.kurobello.tallybook.feature.sync.ui.LocalBackupsMissingEntry

/** The sheets other features own that Profile can reopen; `null` while there is nothing to open. */
@Immutable
internal class AccountEntries(
    val backupsMissing: (() -> Unit)? = null,
    val association: (() -> Unit)? = null,
)

@Composable
internal fun rememberAccountEntries(): AccountEntries {
  val missing = LocalBackupsMissingEntry.current
  val offer = LocalAssociationOfferEntry.current
  val missingAvailable by missing.isAvailable.collectAsStateWithLifecycle()
  val offerAvailable by offer.offerAvailable.collectAsStateWithLifecycle()
  return remember(missing, offer, missingAvailable, offerAvailable) {
    AccountEntries(
        backupsMissing = missing::onOpen.takeIf { missingAvailable },
        association = offer::onOpenOffer.takeIf { offerAvailable },
    )
  }
}
