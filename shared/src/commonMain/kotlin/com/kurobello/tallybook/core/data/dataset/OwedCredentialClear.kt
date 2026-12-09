package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

// Fixed, so a report never carries a subject or the platform's own message.
private class CredentialClearFailedException :
    IllegalStateException("The platform credential clear failed")

/**
 * Finishes the platform credential clear that a silent erase owes, which its clear recorded in the
 * same write that removed the account's record and landed the link as a guest link. The clear is
 * local-only, so it needs no network. A flag that cannot be read and a clear that fails keep the
 * flag for the next start. It never throws, except to propagate cancellation.
 */
class OwedCredentialClear
internal constructor(
    private val retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) {
  @Suppress("TooGenericExceptionCaught")
  suspend fun finish() {
    try {
      attempt()
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.ACCOUNT_LINK_CLEAR_CREDENTIALS, error)
    }
  }

  private suspend fun attempt() {
    // An unreadable flag is already reported by the repository and keeps the debt.
    val owed = (retained.credentialClearOwed.first() as? DataOutcome.Success)?.data ?: false
    if (owed && clearedCredentials()) {
      // A failed clear is reported by the repository; the flag then only repeats a local-only
      // clear.
      retained.clearCredentialClearOwed()
    }
  }

  private suspend fun clearedCredentials(): Boolean {
    val cleared = accountLinks.clearCredentials() is GoogleAccessResult.Success
    if (!cleared) {
      failures.onFailure(
          DataOperation.ACCOUNT_LINK_CLEAR_CREDENTIALS,
          CredentialClearFailedException(),
      )
    }
    return cleared
  }
}
