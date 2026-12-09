package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * What a guest erase deletes and the end it leads to, in an order where every step is safe to
 * repeat: the guest database with its sidecars, the claim its copy was waiting on, the CSV export,
 * and the account link, so the app starts again from the welcome screen like a first launch. Every
 * retained Google dataset and record stays. The owed flag goes last, so an interrupted run is
 * finished by the next start ([OwedGuestErase]).
 *
 * The link goes through the same path as a sign-out, which also clears the platform credential
 * state; it needs no network and touches no Drive.
 */
internal class GuestDataWipe(
    private val storage: AssociationStorage,
    private val retained: RetainedDatasetRepository,
    // Resolved when a wipe runs: the export cache is a platform class that most graphs never need.
    private val artifacts: () -> LocalArtifacts,
    private val accountLinks: AccountLinkRepository,
) {
  /** Throws the first failure and leaves the flag owed. The guest session must not be open. */
  suspend fun run() {
    storage.delete(Dataset.Guest)
    retained.state.first().orThrow().claimed?.let {
      retained.clearGuestPendingErase(it.dataset.subject).orThrow()
    }
    artifacts().clearExports(ExportOwner.Guest)
    accountLinks.signOut().orThrow()
    retained.setGuestEraseOwed(false).orThrow()
  }
}

/**
 * Finishes at startup a guest erase that a kill interrupted, before anything is selected or opened:
 * the person confirmed it, so the old data must not come back as if it had never started. A flag
 * that cannot be read, or a step that fails, leaves it owed for the next start and never stops the
 * rest of [next].
 */
internal class OwedGuestErase(
    private val retained: RetainedDatasetRepository,
    private val wipe: GuestDataWipe,
    private val failures: DataFailureReporter,
    private val next: StartupRecovery,
) : StartupRecovery {
  @Suppress("TooGenericExceptionCaught")
  override suspend fun recover(scope: TransitionScope) {
    try {
      val owed = (retained.guestEraseOwed.first() as? DataOutcome.Success)?.data == true
      if (owed) wipe.run()
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_ERASE_GUEST, error)
    }
    next.recover(scope)
  }

  override suspend fun finishConvergence(opened: Dataset.Google) = next.finishConvergence(opened)
}
