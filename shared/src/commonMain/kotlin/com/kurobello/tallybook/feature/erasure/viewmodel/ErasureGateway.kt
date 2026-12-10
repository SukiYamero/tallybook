package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.auth.OwnerReauthentication
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.dataset.PendingErasureResumer
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow

/** The part of the erasure layer the flow drives, narrow enough to fake in tests. */
internal interface ErasureGateway {
  /** Emits the platform's connectivity hint on collection, then every change. */
  val online: Flow<Boolean>

  /** The linked account's dataset while this phone holds its record, `null` otherwise. */
  val owner: Flow<Dataset.Google?>

  /** One signal per failure of the automatic resume that the person should hear about. */
  val resumeFailures: Flow<Unit>

  /** Reads the local state only: no Drive, no Google and no network. */
  suspend fun preflight(): ErasePreflight

  /** Interactive proof that the person holds [owner]'s account; must start from a user action. */
  suspend fun reauthenticate(owner: Dataset.Google): GoogleAccessResult<GoogleAccount>

  /** Erases the linked account's data or resumes it; `null` when the transition failed. */
  fun erase(): Deferred<ErasureOutcome?>

  /** Runs the automatic resume again, from the person's tap on its failure. */
  fun retryResume()
}

internal class SessionErasureGateway(
    private val erasure: GoogleAccountErasure,
    private val reauthentication: OwnerReauthentication,
    private val resumer: PendingErasureResumer,
    network: NetworkMonitor,
) : ErasureGateway {
  override val online: Flow<Boolean> = network.available

  override val owner: Flow<Dataset.Google?> = erasure.owner

  override val resumeFailures: Flow<Unit> = resumer.failures

  override suspend fun preflight(): ErasePreflight = erasure.preflight()

  override suspend fun reauthenticate(owner: Dataset.Google): GoogleAccessResult<GoogleAccount> =
      reauthentication.confirm(owner)

  override fun erase(): Deferred<ErasureOutcome?> = erasure.erase()

  override fun retryResume() = resumer.retry()
}
