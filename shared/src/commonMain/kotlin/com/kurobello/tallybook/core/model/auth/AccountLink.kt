package com.kurobello.tallybook.core.model.auth

/** How this installation is used: chosen once at first launch and changed later from Profile. */
sealed interface AccountLink {
  /** First launch, and after signing out: the welcome screen asks how to continue. */
  data object Undecided : AccountLink

  data object Guest : AccountLink

  /** Signed in with Drive `appDataFolder` access verified against the same account. */
  data class Google(val account: GoogleAccount) : AccountLink
}
