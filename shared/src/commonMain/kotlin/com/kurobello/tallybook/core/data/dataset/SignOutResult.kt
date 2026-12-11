package com.kurobello.tallybook.core.data.dataset

/** What [DatasetTransitions.signOut] did. */
sealed interface SignOutResult {
  /** The link was cleared and the dataset switch follows. */
  data object SignedOut : SignOutResult

  /** Nothing changed: [reason] says why the person cannot sign out now. */
  data class Refused(val reason: SignOutRefusal) : SignOutResult
}

enum class SignOutRefusal {
  /**
   * The linked account holds a [GuestClaim.Moved] claim, or the data that says so cannot be read:
   * the guest copy must stay a pure safety copy of the account's data until its first base is
   * verified.
   */
  MigrationPending,

  /** The link or the retained store cannot be read, so whether a claim is held is unknown. */
  StorageUnreadable,
}
