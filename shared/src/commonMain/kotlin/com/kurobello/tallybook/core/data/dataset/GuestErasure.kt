package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first

/**
 * "Borrar los datos del modo invitado": deletes the guest database with its sidecars, the claim the
 * guest copy was waiting on and the CSV export, then opens a fresh bootstrapped guest. It needs no
 * network, no account and no Drive, and takes none of them, so it runs offline after the person's
 * confirmation. Every Google dataset, record and the account link are untouched.
 *
 * Closing the guest session completes only when the shell leaves composition, which waits for the
 * next foreground while the Activity is stopped, so it has no timeout and must only be started from
 * the person's confirmation, never from a background path.
 */
class GuestErasure
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val storage: AssociationStorage,
    private val retained: RetainedDatasetRepository,
    private val artifacts: LocalArtifacts,
) {
  /**
   * Running it again after any failure or kill is safe: the file goes first, so a kill before it
   * changes nothing and a kill after it leaves a guest that selection recreates and bootstraps.
   */
  fun erase(): Deferred<Unit?> {
    // Kept across a retry: the failed run's rollback reopens the guest, which would make the retry
    // believe it had not been the open session, and an open Google session is never touched.
    var closedGuest = false
    return transitions.runTransition(TransitionKind.EraseGuest) {
      closedGuest = closedGuest || datasets.sessionDataset() == Dataset.Guest
      if (closedGuest) datasets.close()

      storage.delete(Dataset.Guest)
      // The copy this claim waited to erase is gone; a failure retries safely, the file is deleted.
      retained.state.first().orThrow().claimed?.let {
        retained.clearGuestPendingErase(it.dataset.subject).orThrow()
      }
      artifacts.clearExports()

      if (closedGuest) {
        datasets
            .ensureOpen(Dataset.Guest)
            .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
      }
      // An open Google session never closes here, and no store change tells it the guest is empty.
      transitions.refreshMergeOffer()
    }
  }
}
