package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.feature.association.ui.LocalAssociationOfferEntry
import com.kurobello.tallybook.feature.erasure.ui.LocalErasureEntry
import com.kurobello.tallybook.feature.sync.ui.LocalBackupsMissingEntry
import com.kurobello.tallybook.feature.sync.ui.LocalWholeCopyChoiceEntry

/** The sheets other features own that Profile can reopen; `null` while there is nothing to open. */
@Immutable
internal class AccountEntries(
    val backupsMissing: (() -> Unit)? = null,
    val association: (() -> Unit)? = null,
    val choice: (() -> Unit)? = null,
    val eraseGoogle: (() -> Unit)? = null,
    val pendingErase: PendingEraseEntry? = null,
)

@Composable
internal fun rememberAccountEntries(): AccountEntries {
  val missing = LocalBackupsMissingEntry.current
  val offer = LocalAssociationOfferEntry.current
  val choice = LocalWholeCopyChoiceEntry.current
  val erasure = LocalErasureEntry.current
  val missingAvailable by missing.isAvailable.collectAsStateWithLifecycle()
  val offerAvailable by offer.offerAvailable.collectAsStateWithLifecycle()
  val choiceAvailable by choice.isAvailable.collectAsStateWithLifecycle()
  val pending by erasure.pending.collectAsStateWithLifecycle()
  return remember(
      missing,
      offer,
      choice,
      erasure,
      missingAvailable,
      offerAvailable,
      choiceAvailable,
      pending,
  ) {
    AccountEntries(
        backupsMissing = missing::onOpen.takeIf { missingAvailable },
        association = offer::onOpenOffer.takeIf { offerAvailable },
        choice = choice::onOpen.takeIf { choiceAvailable },
        eraseGoogle = erasure::start,
        pendingErase =
            pendingEraseAction(pending)?.let {
              PendingEraseEntry(
                  it,
                  if (it == PendingEraseAction.Retry) erasure::retry else erasure::signInAsOwner,
              )
            },
    )
  }
}
