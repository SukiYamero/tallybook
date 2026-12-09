package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** What [OwedSignOut.finish] did. */
enum class OwedSignOutOutcome {
  /** No sign-out was owed. */
  NothingOwed,

  /** The link was the owing account's, it is signed out and the flag is cleared. */
  SignedOut,

  /**
   * The link was no longer the owing account's, so nobody was signed out and the flag is cleared.
   */
  StaleFlagCleared,

  /** The sign-out, or clearing the flag of a stale one, failed: the flag stays owed. */
  SignOutFailed,

  /** The flag or the link could not be read: nothing was done and the flag stays. */
  Unreadable,
}

/**
 * Finishes the sign-out that an account erasure owes, which its clear recorded in the same write
 * that removed the account's record. The link is signed out only while it is still that account's:
 * a guest, undecided or another account's link means the person already signed out or into someone
 * else, who must not be signed out. A flag or link that cannot be read and a sign-out that fails
 * keep the flag for the next start. It never throws, except to propagate cancellation.
 */
class OwedSignOut
internal constructor(
    private val retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) {
  /** [afterSignOut] runs once the link is signed out and before its flag is cleared. */
  @Suppress("TooGenericExceptionCaught")
  suspend fun finish(afterSignOut: suspend () -> Unit = {}): OwedSignOutOutcome =
      try {
        attempt(afterSignOut)
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        failures.onFailure(DataOperation.ACCOUNT_LINK_CLEAR, error)
        OwedSignOutOutcome.SignOutFailed
      }

  private suspend fun attempt(afterSignOut: suspend () -> Unit): OwedSignOutOutcome =
      when (val read = retained.signOutPending.first()) {
        is DataOutcome.Failure -> OwedSignOutOutcome.Unreadable
        is DataOutcome.Success ->
            read.data?.let { settle(it, afterSignOut) } ?: OwedSignOutOutcome.NothingOwed
      }

  private suspend fun settle(owed: String, afterSignOut: suspend () -> Unit): OwedSignOutOutcome =
      when (val link = accountLinks.link.first()) {
        is DataOutcome.Failure -> OwedSignOutOutcome.Unreadable
        is DataOutcome.Success ->
            if (link.data.isAccount(owed)) signOut(afterSignOut) else forgetStale()
      }

  private suspend fun forgetStale(): OwedSignOutOutcome =
      if (retained.clearSignOutPending() is DataOutcome.Success) {
        OwedSignOutOutcome.StaleFlagCleared
      } else {
        OwedSignOutOutcome.SignOutFailed
      }

  private suspend fun signOut(afterSignOut: suspend () -> Unit): OwedSignOutOutcome {
    if (accountLinks.signOut() !is DataOutcome.Success) return OwedSignOutOutcome.SignOutFailed
    afterSignOut()
    // A failed clear is reported by the repository and leaves a stale flag the next start forgets.
    retained.clearSignOutPending()
    return OwedSignOutOutcome.SignedOut
  }
}

private fun AccountLink.isAccount(subject: String): Boolean =
    this is AccountLink.Google && account.subject == subject
