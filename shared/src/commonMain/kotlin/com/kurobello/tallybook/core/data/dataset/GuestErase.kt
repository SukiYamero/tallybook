package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncMerge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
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
 * What the guest copy of an account's data is, as the erasure of that account must treat it:
 * [NotPending] (the account holds no claim), [Moved] (the claim is set and the guest holds nothing
 * the dataset would still change), [Diverged] (the guest holds data the dataset lacks), [Unknown]
 * (the guest or the dataset could not be read).
 */
enum class GuestCopyState {
  NotPending,
  Moved,
  Diverged,
  Unknown,
}

private class KeptDivergedGuestException :
    IllegalStateException("Kept a guest that holds data the Google dataset lacks")

/**
 * Deletes the guest database once the Google dataset of the account that holds the guest claim
 * provably backs up its data. The guest file is deleted only on positive evidence: a readable
 * `sync_state` that is `ready`, owned by the record's account, with a base (its own, or one a
 * joined device listed) and nothing left to upload, and a guest that holds nothing the dataset
 * would still change by merging it. Anything else, including a failed read, keeps it.
 *
 * A guest that diverged (data added after a sign-out while the first base was still pending) is
 * kept and its claim turns [GuestClaim.Diverged]: it still holds the moved rows, so no other
 * account may be offered it, while the next selection offers the claimant the merge instead of
 * waiting for an erase that would lose that data.
 *
 * Nothing is deleted while the claiming record carries the erase marker: the guest copy of moved
 * data is erased by that account's Google erasure itself.
 *
 * Callers hold the transition lock, so no session opens or closes meanwhile.
 */
@Suppress("TooManyFunctions") // One read per question the erasures ask of the guest copy.
internal class GuestEraser(
    private val retained: RetainedDatasetRepository,
    private val datasets: ActiveDatasetController,
    private val storage: AssociationStorage,
    private val failures: DataFailureReporter,
) {
  @Suppress("TooGenericExceptionCaught")
  suspend fun eraseIfBackedUp() {
    try {
      val record = movedRecord()
      if (record != null && isBackedUp(record.dataset)) {
        if (guestHoldsMoreThan(record.dataset)) {
          retained.markGuestDiverged(record.dataset.subject).orThrow()
          failures.onFailure(DataOperation.DATASET_ERASE_GUEST, KeptDivergedGuestException())
        } else {
          // Delete first: a crash in between leaves a set flag that the next check clears.
          storage.delete(Dataset.Guest)
          retained.clearGuestPendingErase(record.dataset.subject).orThrow()
        }
      }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_ERASE_GUEST, error)
    }
  }

  /** An unreadable store counts as no claim, as it does for the erase itself. */
  suspend fun hasPendingErase(): Boolean = movedRecord() != null

  /**
   * The only record that may erase the guest: the one holding the claim, and only while it is
   * [GuestClaim.Moved]. Any other account's backup says nothing about the guest's data, and a
   * diverged guest holds data that no backup covers.
   */
  private suspend fun movedRecord(): RetainedRecord? =
      (retained.state.first() as? DataOutcome.Success)?.data?.claimed?.takeIf {
        it.guestClaim == GuestClaim.Moved && !it.googleErasePending
      }

  /**
   * What [record]'s account's erasure would do to the guest copy. Unlike the erase check it reads
   * the record's dataset through a private driver whenever that dataset is not the open session,
   * the guest session included: that is the state of a resumed erasure, and reading a Google
   * database never endangers the guest file. A closing session, an unreadable guest or dataset, or
   * a dataset file that is gone answer [GuestCopyState.Unknown].
   */
  @Suppress("TooGenericExceptionCaught")
  suspend fun guestCopyState(record: RetainedRecord): GuestCopyState =
      when (record.guestClaim) {
        GuestClaim.None -> GuestCopyState.NotPending
        GuestClaim.Diverged -> GuestCopyState.Diverged
        GuestClaim.Moved ->
            try {
              val more = readGoogleDatabase(record.dataset) { guestExceeds(it) }
              when (more) {
                null -> GuestCopyState.Unknown
                true -> GuestCopyState.Diverged
                false -> GuestCopyState.Moved
              }
            } catch (error: CancellationException) {
              throw error
            } catch (_: Exception) {
              GuestCopyState.Unknown
            }
      }

  private suspend fun isBackedUp(google: Dataset.Google): Boolean =
      readGoogle(google) { it.backsUp(google) } == true

  /**
   * Whether merging the guest into the Google dataset would change it. A moved copy never does: its
   * rows carry the stamps the dataset holds, and `SEED` never wins.
   */
  private suspend fun guestHoldsMoreThan(google: Dataset.Google): Boolean {
    val guest = storage.captureGuest().orThrow()
    if (guest.isEmpty()) return false
    val held =
        checkNotNull(readGoogle(google) { storage.capture(it).orThrow() }) {
          "The Google dataset stopped being readable during the guest erase check"
        }
    return holdsMore(guest, held)
  }

  private fun holdsMore(guest: List<SyncAggregate>, held: List<SyncAggregate>): Boolean =
      SyncMerge.merge(held.associateBy { it.key }, guest.asSequence()).changed.isNotEmpty()

  /** [guestHoldsMoreThan] over an already open view of the dataset. */
  private suspend fun guestExceeds(db: AssociationDb): Boolean {
    val guest = storage.captureGuest().orThrow()
    return guest.isNotEmpty() && holdsMore(guest, storage.capture(db).orThrow())
  }

  /**
   * [google]'s database through the open session when it is the open one, else through a private
   * driver; `null` when a session is closing or the file is gone. Only reads: nothing here may
   * decide a delete.
   */
  private suspend fun <T> readGoogleDatabase(
      google: Dataset.Google,
      block: suspend (AssociationDb) -> T,
  ): T? =
      when (val active = datasets.active.value) {
        is ActiveDataset.Closing -> null
        is ActiveDataset.Open ->
            if (active.session.dataset == google) {
              block(storage.of(active.session.scope.get()))
            } else {
              privateRead(google, block)
            }
        ActiveDataset.None -> privateRead(google, block)
      }

  private suspend fun <T> privateRead(
      google: Dataset.Google,
      block: suspend (AssociationDb) -> T,
  ): T? = if (storage.exists(google)) storage.withDatabase(google, block) else null

  /**
   * `null` when [google] cannot be read now: not the open dataset, closing, or its file is gone.
   */
  private suspend fun <T> readGoogle(
      google: Dataset.Google,
      block: suspend (AssociationDb) -> T,
  ): T? =
      when (val active = datasets.active.value) {
        // An open guest or a closing session means the guest file may be in use.
        is ActiveDataset.Closing -> null
        is ActiveDataset.Open ->
            if (active.session.dataset == google) {
              block(storage.of(active.session.scope.get()))
            } else {
              null
            }
        ActiveDataset.None ->
            if (storage.exists(google)) storage.withDatabase(google, block) else null
      }

  private suspend fun AssociationDb.backsUp(google: Dataset.Google): Boolean {
    val (state, outbox) = this.state.readTransaction { current() to outboxSize() }
    return state != null &&
        state.ownerSubject == google.subject &&
        state.association == AssociationState.Ready &&
        state.hasBase &&
        state.staged == null &&
        outbox == 0
  }
}

/**
 * Runs the guest erase check after a coordinator cycle, outside any session and transition. Cycles
 * that complete while a transition holds the lock coalesce into one more check, and a cycle that
 * finds no erase pending never takes the lock.
 */
internal class GuestEraseTrigger(
    private val transitions: DatasetTransitions,
    private val eraser: GuestEraser,
    scope: CoroutineScope,
) : GuestEraseCheck {
  private val completedCycles = Channel<Unit>(Channel.CONFLATED)

  // Collected on the app scope: the coordinator's session may close while the check waits for the
  // transition lock, and the check must neither block that close nor be cancelled by it.
  init {
    scope.launch {
      completedCycles.consumeEach {
        if (eraser.hasPendingErase()) transitions.exclusively { eraser.eraseIfBackedUp() }
      }
    }
  }

  override fun cycleCompleted() {
    completedCycles.trySend(Unit)
  }
}
