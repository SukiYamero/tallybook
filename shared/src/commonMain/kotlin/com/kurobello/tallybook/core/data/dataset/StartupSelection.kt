package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.fold

/** The dataset to open at startup and what to offer once it is open. */
sealed interface StartupSelection {
  /**
   * [access] is [DatasetAccess.SignedOut] when the dataset of the last active account is kept open
   * after signing out. [offerMergeGuest]: the guest dataset holds data created after a sign-out.
   * [guestClaimedByAnother]: the guest has user data that another account holds the claim on, so it
   * is not offered here and the person is told why.
   */
  data class OpenGoogle(
      val dataset: Dataset.Google,
      val access: DatasetAccess,
      val offerMergeGuest: Boolean,
      val guestClaimedByAnother: Boolean = false,
  ) : StartupSelection

  /**
   * [offerAssociation]: a Google account is linked and has no retained dataset yet; the association
   * decides whether it joins its Drive dataset or starts a new one.
   */
  data class OpenGuest(val offerAssociation: Boolean) : StartupSelection

  /** A read failed; the guest opens with backup off and nothing is erased or associated. */
  data class GuestWithError(val reason: DataError) : StartupSelection
}

/**
 * Picks what to open from persisted state alone. Records of accounts other than the linked one
 * never open and never block: only the linked account's record opens `Linked`, and only the last
 * active account's opens `SignedOut`, when [localAccess] allows it.
 *
 * [googleFileExists] keeps a record whose file is gone from opening as a new, empty dataset.
 * [localAccess] is read by the caller only for a [AccountLink.Guest] link, so a broken setting
 * never blocks a linked device.
 */
fun selectStartup(
    link: DataOutcome<AccountLink>,
    store: DataOutcome<RetainedState>,
    guestHasUserData: Boolean,
    localAccess: DataOutcome<Boolean>,
    googleFileExists: (Dataset.Google) -> Boolean,
): StartupSelection =
    when (link) {
      is DataOutcome.Failure -> StartupSelection.GuestWithError(link.error)
      is DataOutcome.Success ->
          store.fold(
              onSuccess = { state ->
                choose(link.data, state, guestHasUserData, localAccess, googleFileExists)
              },
              onFailure = {
                StartupSelection.GuestWithError(DataError.RetainedStoreUnreadable(it))
              },
          )
    }

private fun choose(
    link: AccountLink,
    state: RetainedState,
    guestHasUserData: Boolean,
    localAccess: DataOutcome<Boolean>,
    googleFileExists: (Dataset.Google) -> Boolean,
): StartupSelection =
    when (link) {
      AccountLink.Undecided -> StartupSelection.OpenGuest(offerAssociation = false)
      AccountLink.Guest -> signedOut(state, localAccess, googleFileExists)
      is AccountLink.Google -> linked(link, state, guestHasUserData, googleFileExists)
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
    !googleFileExists(record.dataset) -> missing(record)
    else ->
        StartupSelection.OpenGoogle(
            record.dataset,
            DatasetAccess.Linked,
            offerMergeGuest = guestHasUserData && mergeAllowed(state.claimed, record),
            guestClaimedByAnother =
                guestHasUserData && state.claimed.let { it != null && it != record },
        )
  }
}

// Guest data that a claim covers waits for its claimant: only that account, and only once its
// claim diverged, is offered a merge.
private fun mergeAllowed(claim: RetainedRecord?, own: RetainedRecord): Boolean =
    claim == null || (claim == own && claim.guestClaim == GuestClaim.Diverged)

private fun signedOut(
    state: RetainedState,
    localAccess: DataOutcome<Boolean>,
    googleFileExists: (Dataset.Google) -> Boolean,
): StartupSelection {
  val record =
      state.lastActive?.let(state::recordOf)
          ?: return StartupSelection.OpenGuest(offerAssociation = false)
  return localAccess.fold(
      onSuccess = { enabled ->
        when {
          !enabled -> StartupSelection.OpenGuest(offerAssociation = false)
          !googleFileExists(record.dataset) -> missing(record)
          else ->
              StartupSelection.OpenGoogle(
                  record.dataset,
                  DatasetAccess.SignedOut,
                  offerMergeGuest = false,
              )
        }
      },
      onFailure = StartupSelection::GuestWithError,
  )
}

private fun missing(record: RetainedRecord) =
    StartupSelection.GuestWithError(DataError.RetainedDatasetFileMissing(record.dataset))
