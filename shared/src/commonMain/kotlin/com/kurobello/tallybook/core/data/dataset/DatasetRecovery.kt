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
 * Startup recovery after a crash or failure during association (decision D2). A Google file is
 * deleted only when it is provably an unfinished `building` copy that no record names; the guest
 * file is touched only through [GuestEraser]. A retained dataset whose file is missing is not
 * repaired here: selection turns it into an error and never opens a new dataset.
 *
 * A failed read of the retained record skips everything, because without it no file can be called
 * an orphan.
 */
internal class DatasetRecovery(
    private val retained: RetainedDatasetRepository,
    private val storage: AssociationStorage,
    private val eraser: GuestEraser,
    private val failures: DataFailureReporter,
) : StartupRecovery {
  override suspend fun recover(scope: TransitionScope) {
    val outcome = retained.record.first()
    if (outcome is DataOutcome.Success) {
      val recordedId = outcome.data?.dataset?.id
      storage.googleDatasetIds().filter { it != recordedId }.forEach { discardIfBuilding(it) }
      eraser.eraseIfBackedUp()
    }
  }

  @Suppress("TooGenericExceptionCaught")
  private suspend fun discardIfBuilding(id: DatasetId) {
    val orphan = Dataset.Google(id, ORPHAN_SUBJECT)
    try {
      when (storage.withDatabase(orphan) { it.state.read()?.association }) {
        AssociationState.Building -> storage.delete(orphan)
        AssociationState.Ready -> keep("a ready dataset that no record names")
        null -> keep("a dataset file without sync state")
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
