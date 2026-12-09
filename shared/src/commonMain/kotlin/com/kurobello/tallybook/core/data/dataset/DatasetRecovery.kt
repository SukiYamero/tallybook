package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

// Only the ID names the file; the subject is never read for an orphan.
private const val ORPHAN_SUBJECT = "orphan"

private class KeptOrphanException(reason: String) : IllegalStateException(reason)

/**
 * Startup recovery after a crash or failure during association (decision D2). The guest file is
 * touched only through [GuestEraser]; a Google file is deleted only under the condition of
 * [discardIfAbandonedBuild]. A retained dataset whose file is missing is not repaired here:
 * selection turns it into an error and never opens a new dataset.
 */
internal class DatasetRecovery(
    private val retained: RetainedDatasetRepository,
    private val storage: AssociationStorage,
    private val eraser: GuestEraser,
    private val failures: DataFailureReporter,
) : StartupRecovery {
  override suspend fun recover(scope: TransitionScope) {
    val outcome = retained.record.first()
    // A failed read of the record means no file can be called unrecorded, so nothing is deleted.
    if (outcome is DataOutcome.Success) {
      storage.googleDatasetIds().forEach { discardIfAbandonedBuild(it, outcome.data) }
      eraser.eraseIfBackedUp()
    }
  }

  /**
   * Deletes the Google file of [id], sidecars first, only when ALL of these hold; otherwise it is
   * kept, and reported unless a record names it:
   * 1. The record read succeeded ([record] is its value) and [record] does not name [id]; a record
   *    that names it, with or without `guestPendingErase`, is never touched.
   * 2. The guest database still exists.
   * 3. The file is readable and has a `sync_state` row whose association is `building`.
   * 4. It has no verified base, nothing staged and no applied file.
   *
   * A `ready` marker, a missing `sync_state` row and an unreadable file are always kept.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun discardIfAbandonedBuild(id: DatasetId, record: RetainedDatasetRecord?) {
    if (record?.dataset?.id == id) return
    val orphan = Dataset.Google(id, ORPHAN_SUBJECT)
    try {
      if (!storage.exists(Dataset.Guest)) {
        keep("a dataset file while the guest database is missing")
        return
      }
      val (state, applied) =
          storage.withDatabase(orphan) { it.state.readTransaction { current() to appliedFiles() } }
      when {
        state == null -> keep("a dataset file without sync state")
        state.association != AssociationState.Building ->
            keep("a dataset that no record names and is not building")
        state.verifiedBaseFileId != null || state.staged != null || applied.isNotEmpty() ->
            keep("a building dataset that has a base, a staged file or an applied file")
        else -> storage.delete(orphan)
      }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_RECOVER_ORPHAN, error)
    }
  }

  private fun keep(reason: String) {
    failures.onFailure(DataOperation.DATASET_RECOVER_ORPHAN, KeptOrphanException("Kept $reason"))
  }
}
