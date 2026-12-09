package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.map

/** The dataset to open at startup and what to offer once it is open. */
sealed interface StartupSelection {
  /** [offerMergeGuest]: the guest dataset holds data created after a sign-out. */
  data class OpenGoogle(val dataset: Dataset.Google, val offerMergeGuest: Boolean) :
      StartupSelection

  /** [offerAssociation]: a Google account is linked and no retained dataset exists yet. */
  data class OpenGuest(val offerAssociation: Boolean) : StartupSelection

  /** The linked account is not the owner of the dataset this device retains. */
  data class Blocked(val retainedOwner: Dataset.Google) : StartupSelection

  /** A read failed; the guest opens with backup off and nothing is erased or associated. */
  data class GuestWithError(val reason: DataError) : StartupSelection
}

fun selectStartup(
    link: DataOutcome<AccountLink>,
    retained: DataOutcome<RetainedDatasetRecord?>,
    guestHasUserData: Boolean,
): StartupSelection =
    link
        .andThen { accountLink ->
          retained.map { record -> choose(accountLink, record, guestHasUserData) }
        }
        .fold(onSuccess = { it }, onFailure = StartupSelection::GuestWithError)

private fun choose(
    link: AccountLink,
    record: RetainedDatasetRecord?,
    guestHasUserData: Boolean,
): StartupSelection =
    when (link) {
      AccountLink.Undecided,
      AccountLink.Guest -> StartupSelection.OpenGuest(offerAssociation = false)
      is AccountLink.Google ->
          when {
            record == null -> StartupSelection.OpenGuest(offerAssociation = true)
            record.dataset.subject == link.account.subject ->
                StartupSelection.OpenGoogle(
                    record.dataset,
                    // Guest data that already moved waits for its erase, not for a second move.
                    offerMergeGuest = guestHasUserData && !record.guestPendingErase,
                )
            else -> StartupSelection.Blocked(record.dataset)
          }
    }
