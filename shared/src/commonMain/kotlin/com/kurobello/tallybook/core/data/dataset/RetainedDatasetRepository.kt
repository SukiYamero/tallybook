package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.flow.Flow

/**
 * [convergedFrom] is the former dataset of a convergence whose local file still has to be deleted;
 * it never equals [dataset]'s own ID.
 */
data class RetainedDatasetRecord(
    val dataset: Dataset.Google,
    val guestPendingErase: Boolean,
    val convergedFrom: DatasetId? = null,
)

/**
 * Device-scoped record of the single Google dataset this installation keeps, with the
 * `guestPendingErase` flag that survives a crash between linking and erasing the guest data.
 */
interface RetainedDatasetRepository {
  /**
   * `Success(null)` means no record exists. A read failure or a stored record that is not valid is
   * a [DataOutcome.Failure], so a caller never mistakes an unreadable record for an empty slot.
   */
  val record: Flow<DataOutcome<RetainedDatasetRecord?>>

  /**
   * Stores [dataset] and [guestPendingErase] in one write. Retaining the dataset that is already
   * stored succeeds without changing the record; any other dataset fails with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict].
   */
  suspend fun retain(dataset: Dataset.Google, guestPendingErase: Boolean): DataOutcome<Unit>

  /**
   * Arms the flag of the stored record, for guest data that moved into the dataset it names after
   * the record was written: [retain] of an already stored dataset never re-arms it. Without a
   * record it fails with [com.kurobello.tallybook.core.model.DataError.InvalidInput].
   */
  suspend fun markGuestPendingErase(): DataOutcome<Unit>

  suspend fun clearGuestPendingErase(): DataOutcome<Unit>

  /**
   * Replaces the retained dataset [from] with [to] in one write, keeping `guestPendingErase`, and
   * records [from] as `convergedFrom` so a crash before its file is deleted is finished by
   * recovery. Repeating a call that already took effect succeeds without writing.
   *
   * Both datasets must belong to the same subject, which must be the stored record's. Any other
   * record fails and writes nothing: no record or equal IDs with
   * [com.kurobello.tallybook.core.model.DataError.InvalidInput], a record of another subject or
   * dataset, or one that still has a pending `convergedFrom`, with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict].
   */
  suspend fun convergeTo(from: Dataset.Google, to: Dataset.Google): DataOutcome<Unit>

  /**
   * Clears only `convergedFrom` of the record of [subject]. Without a record it succeeds and writes
   * nothing; a record of another subject fails with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict].
   */
  suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit>

  /** Frees the slot; reserved for erasing the retained dataset. */
  suspend fun clear(): DataOutcome<Unit>
}
