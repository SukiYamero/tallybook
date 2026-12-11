package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.Deferred

/**
 * "Borrar datos de invitado": deletes the guest database with its sidecars and the CSV export, then
 * clears the account link, so the app starts again from the welcome screen like a first launch
 * ([GuestDataWipe]). While a record holds the guest claim it fails before anything changes, as any
 * failure does. It needs no network, no account and no Drive, so it runs offline after the person's
 * confirmation. Every Google dataset and record is untouched.
 *
 * The erase is owed from its first step: a kill anywhere after that is finished by the next start
 * ([OwedGuestErase]), so the old data never comes back as if the erase had not happened. A failed
 * run is not owed any more, since its person sees the failure and decides whether to retry.
 *
 * Closing the guest session completes only when the shell leaves composition, which waits for the
 * next foreground while the Activity is stopped, so it has no timeout and must only be started from
 * the person's confirmation, never from a background path.
 */
class GuestErasure
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val retained: RetainedDatasetRepository,
    private val wipe: GuestDataWipe,
) {
  /**
   * A failure leaves the guest open again and the transition idle: the caller owns the message, and
   * calling this again is the retry.
   */
  fun erase(): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.EraseGuest) {
        wipe.checkAllowed()
        retained.setGuestEraseOwed(true).orThrow()
        onFailure { retained.setGuestEraseOwed(false) }
        if (datasets.sessionDataset() == Dataset.Guest) datasets.close()
        wipe.run()
        datasets
            .ensureOpen(Dataset.Guest)
            .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
      }
}
