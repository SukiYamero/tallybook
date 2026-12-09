package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold

/** The dataset to open at startup and what to offer once it is open. */
sealed interface StartupSelection {
  /** [offerMergeGuest]: the guest dataset holds data that this account may be offered. */
  data class OpenGoogle(val dataset: Dataset.Google, val offerMergeGuest: Boolean) :
      StartupSelection

  /**
   * [offerAssociation]: a Google account is linked and has no retained dataset yet; the association
   * decides whether it joins its Drive dataset or starts a new one.
   */
  data class OpenGuest(val offerAssociation: Boolean) : StartupSelection

  /**
   * The dataset that would open belongs to an account whose Google erasure is unfinished: it cannot
   * open until that erasure finishes. The guest opens and nothing is offered, so no association or
   * merge can start while the account's data waits to be erased.
   */
  data class ErasePending(val dataset: Dataset.Google) : StartupSelection

  /** A read failed; the guest opens with backup off and nothing is erased or associated. */
  data class GuestWithError(val reason: DataError) : StartupSelection
}

/**
 * Picks what to open from persisted state alone. Records of accounts other than the linked one
 * never open and never block, so a signed-out account's dataset stays hidden until that account
 * signs in again. A dataset whose record carries the erase marker never opens
 * ([StartupSelection.ErasePending]), and the marker wins over a missing file: the erasure's own
 * resume is what removes the file.
 *
 * [signOutPending] is the subject whose erasure still owes a sign-out: while the link is still that
 * account's, startup opens the guest without offering anything, since the account has no data left
 * and must not be associated again before the sign-out lands. A link to any other account is
 * selected normally.
 *
 * [googleFileExists] keeps a record whose file is gone from opening as a new, empty dataset.
 */
fun selectStartup(
    link: DataOutcome<AccountLink>,
    store: DataOutcome<RetainedState>,
    guestHasUserData: Boolean,
    signOutPending: DataOutcome<String?>,
    googleFileExists: (Dataset.Google) -> Boolean,
): StartupSelection =
    when (link) {
      is DataOutcome.Failure -> StartupSelection.GuestWithError(link.error)
      is DataOutcome.Success ->
          signOutPending.fold(
              onSuccess = { owed ->
                store.fold(
                    onSuccess = { state ->
                      choose(link.data, state, owed, guestHasUserData, googleFileExists)
                    },
                    onFailure = {
                      StartupSelection.GuestWithError(DataError.RetainedStoreUnreadable(it))
                    },
                )
              },
              onFailure = StartupSelection::GuestWithError,
          )
    }

private fun choose(
    link: AccountLink,
    state: RetainedState,
    signOutPending: String?,
    guestHasUserData: Boolean,
    googleFileExists: (Dataset.Google) -> Boolean,
): StartupSelection =
    when {
      link is AccountLink.Google && link.account.subject == signOutPending ->
          StartupSelection.OpenGuest(offerAssociation = false)
      link is AccountLink.Google -> linked(link, state, guestHasUserData, googleFileExists)
      else -> StartupSelection.OpenGuest(offerAssociation = false)
    }

private fun linked(
    link: AccountLink.Google,
    state: RetainedState,
    guestHasUserData: Boolean,
    googleFileExists: (Dataset.Google) -> Boolean,
): StartupSelection {
  val record = state.recordOf(link.account.subject)
  return when {
    record == null -> StartupSelection.OpenGuest(offerAssociation = true)
    record.googleErasePending -> StartupSelection.ErasePending(record.dataset)
    !googleFileExists(record.dataset) -> missing(record)
    else ->
        StartupSelection.OpenGoogle(
            record.dataset,
            offerMergeGuest = guestHasUserData && mergeAllowed(state.claimed, record),
        )
  }
}

// Guest data that a claim covers waits for its claimant: only that account, and only once its
// claim diverged, is offered a merge.
internal fun mergeAllowed(claim: RetainedRecord?, own: RetainedRecord): Boolean =
    claim == null || (claim == own && claim.guestClaim == GuestClaim.Diverged)

private fun missing(record: RetainedRecord) =
    StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(record.dataset))
