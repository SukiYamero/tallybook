package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first

/** Why a local erase changed nothing. */
enum class LocalEraseRefusal {
  /**
   * The guest holds data of the person's own that the Google dataset lacks, or it could not be
   * read, so deleting the guest copy that goes with the account's data might lose it.
   */
  GuestCopyDiverged,
}

sealed interface LocalEraseResult {
  data object Erased : LocalEraseResult

  /** Nothing was changed. */
  data class Refused(val reason: LocalEraseRefusal) : LocalEraseResult
}

/**
 * Decision D3, "Borrar de este teléfono": removes the open Google dataset's account's data from
 * this phone (see [RetainedDatasetEraser]); other accounts' datasets, copies and records are
 * untouched. The account link stays, so the next selection opens the guest with the association
 * offer. Nothing is written to Drive and no erasure record exists.
 *
 * The guest copy of the account's moved data goes with it, so the account's rows are never left in
 * the guest ([GuestCopyState.Moved]); a copy that is diverged or cannot be read refuses the erase,
 * and there is no way to delete it knowingly: backing up again finishes passing it on.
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
    private val guestEraser: GuestEraser,
) {
  /**
   * Erases the account whose dataset is open, then opens the guest. Running it again after a
   * failure is safe: every step tolerates having already happened.
   */
  fun erase(): Deferred<LocalEraseResult?> {
    // Kept across a retry: the failed run's rollback reopens the guest, and the retry must still
    // erase the account that was open when the person confirmed, never another one, and with the
    // guest-copy decision it was confirmed under, which a half-erased dataset can no longer answer.
    var target: Dataset.Google? = null
    var alsoGuestCopy: Boolean? = null
    return transitions.runTransition(TransitionKind.EraseGoogleData) {
      target = target ?: datasets.sessionDataset() as? Dataset.Google
      val owner = target
      val record = owner?.let { retained.state.first().orThrow().recordOf(it.subject) }
      if (record != null && alsoGuestCopy == null) {
        alsoGuestCopy =
            guestCopyRule(record)
                ?: return@runTransition LocalEraseResult.Refused(
                    LocalEraseRefusal.GuestCopyDiverged
                )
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
          .ensureOpen(Dataset.Guest, DatasetAccess.Linked)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
      LocalEraseResult.Erased
    }
  }

  /** Whether the guest copy goes too; `null` when the copy forbids the erase. */
  private suspend fun guestCopyRule(record: RetainedRecord): Boolean? =
      when (guestEraser.guestCopyState(record)) {
        GuestCopyState.NotPending -> false
        GuestCopyState.Moved -> true
        GuestCopyState.Diverged,
        GuestCopyState.Unknown -> null
      }
}
