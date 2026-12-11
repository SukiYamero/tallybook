package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * The guest erase refused because a record holds the [GuestClaim.Moved] claim: that guest copy is
 * the account's data, and possibly its only copy until the first base is verified. Nothing was
 * deleted.
 */
internal class GuestEraseRefusedException :
    IllegalStateException("The guest holds the data of an account that is not backed up yet")

/**
 * Whether the guest data may be erased on its own: not while a record holds the claim, and never on
 * a guess when the store cannot be read.
 */
internal fun RetainedDatasetRepository.guestEraseOffered(): Flow<Boolean> =
    state
        .map { outcome -> outcome is DataOutcome.Success && outcome.data.claimed == null }
        .distinctUntilChanged()

/**
 * What a guest erase deletes and the end it leads to, in an order where every step is safe to
 * repeat: the guest database with its sidecars, the CSV export, and the account link, so the app
 * starts again from the welcome screen like a first launch. Every retained Google dataset and
 * record stays. The owed flag goes last, so an interrupted run is finished by the next start
 * ([OwedGuestErase]).
 *
 * A record that holds a [GuestClaim.Moved] claim makes the guest the account's data, so the wipe
 * refuses before it deletes anything: the entry is not offered then, and this is the defence for a
 * caller that reaches it anyway.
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
  /** Throws [GuestEraseRefusedException] when a record holds the guest claim. */
  suspend fun checkAllowed() {
    if (retained.state.first().orThrow().claimed != null) throw GuestEraseRefusedException()
  }

  /**
   * Throws the first failure and leaves the flag owed, or [GuestEraseRefusedException] with nothing
   * deleted. The guest session must not be open.
   */
  suspend fun run() {
    checkAllowed()
    storage.delete(Dataset.Guest)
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
    } catch (_: GuestEraseRefusedException) {
      // The claim outranks an erase that was owed before it: forgetting it keeps the guest data
      // from being erased by a later start once the claim clears.
      retained.setGuestEraseOwed(false)
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_ERASE_GUEST, error)
    }
    next.recover(scope)
  }

  override suspend fun finishConvergence(opened: Dataset.Google) = next.finishConvergence(opened)
}
