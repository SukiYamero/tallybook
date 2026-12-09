package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AssociationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Told by a sync coordinator that one of its cycles ran to its end. */
internal fun interface GuestEraseCheck {
  fun cycleCompleted()

  companion object {
    val None = GuestEraseCheck {}
  }
}

/**
 * Deletes the guest database once the retained Google dataset provably backs up its data. The guest
 * file is deleted only on positive evidence: a readable `sync_state` that is `ready`, owned by the
 * record's account, with a verified base and nothing left to upload. Anything else, including a
 * failed read, keeps it.
 *
 * Callers hold the transition lock, so no session opens or closes meanwhile.
 */
internal class GuestEraser(
    private val retained: RetainedDatasetRepository,
    private val datasets: ActiveDatasetController,
    private val storage: AssociationStorage,
    private val failures: DataFailureReporter,
) {
  @Suppress("TooGenericExceptionCaught")
  suspend fun eraseIfBackedUp() {
    try {
      val record = (retained.record.first() as? DataOutcome.Success)?.data
      if (record != null && record.guestPendingErase && isBackedUp(record.dataset)) {
        // Delete first: a crash in between leaves a set flag that the next check clears.
        storage.delete(Dataset.Guest)
        retained.clearGuestPendingErase().orThrow()
      }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_ERASE_GUEST, error)
    }
  }

  private suspend fun isBackedUp(google: Dataset.Google): Boolean =
      when (val active = datasets.active.value) {
        // An open guest or a closing session means the guest file may be in use.
        is ActiveDataset.Closing -> false
        is ActiveDataset.Open ->
            active.session.dataset == google &&
                storage.of(active.session.scope.get()).backsUp(google)
        ActiveDataset.None ->
            storage.exists(google) && storage.withDatabase(google) { it.backsUp(google) }
      }

  private suspend fun AssociationDb.backsUp(google: Dataset.Google): Boolean {
    val (state, outbox) = this.state.readTransaction { current() to outboxSize() }
    return state != null &&
        state.ownerSubject == google.subject &&
        state.association == AssociationState.Ready &&
        state.verifiedBaseFileId != null &&
        state.staged == null &&
        outbox == 0
  }
}

/** Runs the guest erase check after a coordinator cycle, outside any session and transition. */
internal class GuestEraseTrigger(
    private val transitions: DatasetTransitions,
    private val eraser: GuestEraser,
    private val scope: CoroutineScope,
) : GuestEraseCheck {
  // Launched on the app scope: the coordinator's session may close while the check waits for the
  // transition lock, and the check must neither block that close nor be cancelled by it.
  override fun cycleCompleted() {
    scope.launch { transitions.exclusively { eraser.eraseIfBackedUp() } }
  }
}
