package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.flow.Flow

/**
 * Who holds the guest's data. [Moved]: the guest was moved into this account's dataset and waits
 * for its first verified base. [Diverged]: the guest then gained data of its own and still holds
 * the moved rows. At most one record holds a claim other than [None].
 */
enum class GuestClaim {
  None,
  Moved,
  Diverged,
}

/**
 * [convergedFrom] is the former dataset of a convergence whose local file still has to be deleted;
 * it never equals [dataset]'s own ID. [googleErasePending] is the unfinished-erase marker of this
 * account.
 */
data class RetainedRecord(
    val dataset: Dataset.Google,
    val guestClaim: GuestClaim,
    val convergedFrom: DatasetId? = null,
    val googleErasePending: Boolean = false,
)

/** [lastActive] is the subject of the record that was active last, when one still exists. */
data class RetainedState(val records: List<RetainedRecord>, val lastActive: String?) {
  fun recordOf(subject: String): RetainedRecord? = records.firstOrNull {
    it.dataset.subject == subject
  }

  /** The record that holds the guest claim; at most one does. */
  val claimed: RetainedRecord?
    get() = records.firstOrNull { it.guestClaim != GuestClaim.None }

  /** Whether any record names [id], as its dataset or as the former one of a convergence. */
  fun names(id: DatasetId): Boolean = records.any { it.dataset.id == id || it.convergedFrom == id }

  internal fun replacing(
      subject: String,
      transform: (RetainedRecord) -> RetainedRecord,
  ): RetainedState =
      copy(records = records.map { if (it.dataset.subject == subject) transform(it) else it })

  internal fun idsUsedExcept(subject: String): Set<DatasetId> =
      records
          .filter { it.dataset.subject != subject }
          .flatMapTo(mutableSetOf()) { listOfNotNull(it.dataset.id, it.convergedFrom) }

  companion object {
    val Empty = RetainedState(emptyList(), lastActive = null)
  }
}

/**
 * Device-scoped record of every Google dataset this installation keeps, one per account, with the
 * guest claim that survives a crash between linking and erasing the guest data. Every operation is
 * one atomic write.
 */
interface RetainedDatasetRepository {
  /**
   * A read failure, a document that is not valid or one that breaks an invariant is a
   * [DataOutcome.Failure], so a caller never mistakes an unreadable store for an empty one.
   */
  val state: Flow<DataOutcome<RetainedState>>

  /** The record of [subject], derived from [state]. */
  fun record(subject: String): Flow<DataOutcome<RetainedRecord?>>

  /**
   * Adds the record of [dataset]'s subject and makes it the last active. Retaining the dataset that
   * is already stored leaves its flags alone and only sets the last active. Another ID for the same
   * subject, or an ID that another record uses, fails with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict]; so does
   * [guestPendingErase] while another subject holds the guest claim.
   */
  suspend fun retain(dataset: Dataset.Google, guestPendingErase: Boolean): DataOutcome<Unit>

  /**
   * Sets the claim of [subject] to [GuestClaim.Moved], for guest data that moved into the dataset
   * after its record was written: [retain] of an already stored dataset never re-arms it. Without a
   * record it fails with [com.kurobello.tallybook.core.model.DataError.InvalidInput]; while another
   * subject holds the claim, with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict].
   */
  suspend fun markGuestPendingErase(subject: String): DataOutcome<Unit>

  /** Like [markGuestPendingErase], for [GuestClaim.Diverged]. */
  suspend fun markGuestDiverged(subject: String): DataOutcome<Unit>

  /** Releases the claim of [subject]; without a record it succeeds and writes nothing. */
  suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit>

  /**
   * Replaces the retained dataset [from] with [to] in one write, keeping the flags, and records
   * [from] as `convergedFrom` so a crash before its file is deleted is finished by recovery.
   * Repeating a call that already took effect succeeds without writing.
   *
   * Both datasets must belong to the same subject, whose record must exist. Any other case fails
   * and writes nothing: equal IDs or no record with
   * [com.kurobello.tallybook.core.model.DataError.InvalidInput]; a record that names neither
   * dataset, one that still has a pending `convergedFrom`, or a [to] that another record uses, with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict].
   */
  suspend fun convergeTo(from: Dataset.Google, to: Dataset.Google): DataOutcome<Unit>

  /** Clears only `convergedFrom` of [subject]'s record; without a record it writes nothing. */
  suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit>

  /** [subject] must name a record, or be `null` to leave none active. */
  suspend fun setLastActive(subject: String?): DataOutcome<Unit>

  /** Removes the record of [subject] only, and the last active when it named that subject. */
  suspend fun clear(subject: String): DataOutcome<Unit>
}

/**
 * The record of [subject]; the only record when there is no subject to ask for. A subject without a
 * record never falls back to another account's.
 */
internal fun RetainedState.recordFor(subject: String?): RetainedRecord? =
    if (subject != null) recordOf(subject) else records.singleOrNull()
