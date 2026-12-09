package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.OwnerReauthentication
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** The part of the erasure layer the flow drives, narrow enough to fake in tests. */
internal interface ErasureGateway {
  val transition: StateFlow<TransitionState>

  /** Emits the platform's connectivity hint on collection, then every change. */
  val online: Flow<Boolean>

  /** The datasets whose Google erasure is unfinished; empty while the store cannot be read. */
  val markedOwners: Flow<List<Dataset.Google>>

  /**
   * The subject of the stored Google link, `null` when none is linked or the link is unreadable.
   */
  val linkedSubject: Flow<String?>

  /** The email of the stored Google link, `null` when none is linked or the link is unreadable. */
  suspend fun linkedEmail(): String?

  suspend fun preflight(): ErasePreflight

  /**
   * Signs the linked account out so the welcome screen offers every account again; nothing when
   * none is linked. Its data stays on the phone, hidden, and returns when it signs in again.
   */
  suspend fun signOutLinkedAccount()

  /** Interactive proof that the person holds [owner]'s account; must start from a user action. */
  suspend fun reauthenticate(owner: Dataset.Google): GoogleAccessResult<GoogleAccount>

  /** Erases the linked account's data or resumes it; `null` when the transition failed. */
  fun erase(): Deferred<ErasureOutcome?>
}

internal class SessionErasureGateway(
    private val transitions: DatasetTransitions,
    private val erasure: GoogleAccountErasure,
    private val reauthentication: OwnerReauthentication,
    retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    network: NetworkMonitor,
) : ErasureGateway {
  override val transition: StateFlow<TransitionState> = transitions.state

  override val online: Flow<Boolean> = network.available

  override val markedOwners: Flow<List<Dataset.Google>> =
      retained.state
          .map { outcome ->
            (outcome as? DataOutcome.Success)
                ?.data
                ?.records
                .orEmpty()
                .filter { it.googleErasePending != null }
                .map { it.dataset }
          }
          .distinctUntilChanged()

  override val linkedSubject: Flow<String?> =
      accountLinks.link
          .map { outcome ->
            ((outcome as? DataOutcome.Success)?.data as? AccountLink.Google)?.account?.subject
          }
          .distinctUntilChanged()

  override suspend fun linkedEmail(): String? =
      ((accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google)
          ?.account
          ?.email

  override suspend fun preflight(): ErasePreflight = erasure.preflight()

  override suspend fun signOutLinkedAccount() {
    if (linkedSubject.first() != null) transitions.signOut().join()
  }

  override suspend fun reauthenticate(owner: Dataset.Google): GoogleAccessResult<GoogleAccount> =
      reauthentication.confirm(owner)

  override fun erase(): Deferred<ErasureOutcome?> = erasure.erase()
}
