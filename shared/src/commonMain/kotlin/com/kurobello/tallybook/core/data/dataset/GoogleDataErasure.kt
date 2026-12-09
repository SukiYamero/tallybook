package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first

/**
 * Decision D3, "Borrar de este teléfono": removes the retained Google dataset from this phone. The
 * account link stays, so the next selection opens the guest with the association offer. Nothing is
 * written to Drive and no erasure record exists.
 *
 * It closes the session, and that close completes only when the shell leaves composition, which
 * waits for the next foreground while the Activity is stopped. It therefore has no timeout and must
 * only be started from the person's confirmation, never from a background path.
 */
class GoogleDataErasure
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val retained: RetainedDatasetRepository,
    private val storage: AssociationStorage,
) {
  /**
   * Closes the Google session when it is the open one, deletes its file (sidecars first), clears
   * the retained record in one DataStore edit and opens the guest. The file goes before the record:
   * a kill in between leaves a record whose file is missing, which startup selection reports as
   * `GuestWithError(RetainedDatasetFileMissing)` and never replaces with an empty dataset; its
   * retry clears that record ([DatasetTransitions.retrySelection]). The reverse order would leave
   * an unrecorded file that recovery keeps and reports on every start.
   *
   * Running it again after a failure is safe: every step tolerates having already happened.
   */
  fun erase(): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.EraseGoogleData) {
        val record = retained.record.first().orThrow()
        if (record != null) {
          if (datasets.sessionDataset() == record.dataset) datasets.close()
          storage.delete(record.dataset)
          retained.clear().orThrow()
        }
        datasets
            .ensureOpen(Dataset.Guest, DatasetAccess.Linked)
            .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
      }
}

private fun ActiveDatasetController.sessionDataset(): Dataset? =
    when (val current = active.value) {
      ActiveDataset.None -> null
      is ActiveDataset.Open -> current.session.dataset
      is ActiveDataset.Closing -> current.session.dataset
    }
