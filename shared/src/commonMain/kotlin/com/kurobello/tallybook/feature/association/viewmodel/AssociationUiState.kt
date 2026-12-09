package com.kurobello.tallybook.feature.association.viewmodel

import com.kurobello.tallybook.core.model.sync.AssociationCounts

/**
 * What the association sheet asks or tells; progress and failures belong to the transition host.
 */
internal sealed interface AssociationSheet {
  /** Offers moving this device's data into the account behind [email]. */
  data class Offer(val email: String) : AssociationSheet {
    // The email identifies a person and must not reach logs through the data-class default.
    override fun toString(): String = "Offer"
  }

  /** Offers merging the guest data created after a sign-out; [counts] is what would move. */
  data class MergeGuest(val counts: AssociationCounts) : AssociationSheet

  /**
   * The account already has Tallybook data; confirming adds what [counts] says this phone holds to
   * it.
   */
  data class Join(val email: String, val counts: AssociationCounts) : AssociationSheet {
    // The email identifies a person and must not reach logs through the data-class default.
    override fun toString(): String = "Join(counts=$counts)"
  }

  /** The account's files were written by a newer app; [canOpenStore] says the update is one tap. */
  data class UpdateRequired(val canOpenStore: Boolean) : AssociationSheet

  /** The account's files cannot be read right now; asking again is safe. */
  data object Unreadable : AssociationSheet

  /** A backup of the guest data would not fit, so nothing moves. */
  data object TooLarge : AssociationSheet

  /**
   * The guest data is held by another account until that account finishes backing it up. Nothing
   * here moves or copies it: the person can only close the sheet or sign in with that account.
   */
  data object GuestClaimedElsewhere : AssociationSheet

  /** Drive or the guest data could not be read; asking again is safe. */
  data object InspectFailed : AssociationSheet
}

/** [isWorking]: a dataset transition is running, so its own screen covers the sheet. */
internal data class AssociationUiState(
    val sheet: AssociationSheet? = null,
    val isWorking: Boolean = false,
) {
  val isSheetVisible: Boolean
    get() = sheet != null && !isWorking

  val canConfirm: Boolean
    get() =
        !isWorking &&
            (sheet is AssociationSheet.Offer ||
                sheet is AssociationSheet.MergeGuest ||
                sheet is AssociationSheet.Join)
}
