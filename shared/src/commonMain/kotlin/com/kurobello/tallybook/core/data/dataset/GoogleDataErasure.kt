package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first

/**
 * Decision D3, "Borrar de este teléfono": removes the open Google dataset's account's data from
 * this phone (see [RetainedDatasetEraser]); other accounts' datasets, copies and records are
 * untouched. The account link stays, so the next selection opens the guest with the association
 * offer. Nothing is written to Drive and no erasure record exists.
 *
 * The guest copy of the account's moved data goes with it, so the account's rows are never left in
 * the guest. The decision reads the persisted claim, never the guest or the dataset, so a copy that
 * cannot be read is deleted too and the erase is never refused.
 *
 * It closes the session, and that close completes only when the shell leaves composition, which
 * waits for the next foreground while the Activity is stopped. It therefore has no timeout and must
 * only be started from the person's confirmation, never from a background path.
 */
class GoogleDataErasure
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val eraser: RetainedDatasetEraser,
    private val retained: RetainedDatasetRepository,
) {
  /**
   * Erases the account whose dataset is open, then opens the guest. Running it again after a
   * failure is safe: every step tolerates having already happened.
   */
  fun erase(): Deferred<Unit?> {
    // Kept across a retry: the failed run's rollback reopens the guest, and the retry must still
    // erase the account that was open when the person confirmed, never another one, and with the
    // guest-copy decision it was confirmed under, which the cleared record can no longer answer.
    var target: Dataset.Google? = null
    var alsoGuestCopy: Boolean? = null
    return transitions.runTransition(TransitionKind.EraseGoogleData) {
      target = target ?: datasets.sessionDataset() as? Dataset.Google
      val owner = target
      val record = owner?.let { retained.state.first().orThrow().recordOf(it.subject) }
      if (record != null && alsoGuestCopy == null) {
        alsoGuestCopy = record.guestClaim == GuestClaim.Moved
      }
      owner?.let {
        eraser.eraseLocal(
            subject = it.subject,
            scope = LocalEraseScope.RetainedDataset,
            authority = ClearAuthority.LocalErase,
            alsoGuestCopy = alsoGuestCopy == true,
        )
      }
      datasets
          .ensureOpen(Dataset.Guest)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
    }
  }
}
