@file:Suppress("TooManyFunctions") // One pure transition per repository operation.

package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId

/**
 * The pure state transitions behind [RetainedDatasetRepository]. Each returns the state to store,
 * the same state when there is nothing to change, or the failure; none touches the store.
 */
private fun conflict(): DataOutcome<RetainedState> =
    DataOutcome.Failure(DataError.RetainedDatasetConflict())

private fun invalid(message: String): DataOutcome<RetainedState> =
    DataOutcome.Failure(DataError.InvalidInput(message))

private fun erasePending(): DataOutcome<RetainedState> =
    DataOutcome.Failure(DataError.ErasePendingException())

internal fun RetainedState.retaining(
    dataset: Dataset.Google,
    claim: GuestClaim,
): DataOutcome<RetainedState> {
  val existing = recordOf(dataset.subject)
  return when {
    existing?.eraseLocked == true -> erasePending()
    // The flags of a stored record are never re-armed or cleared by a repeated association.
    existing != null ->
        if (existing.dataset.id == dataset.id) {
          DataOutcome.Success(this)
        } else {
          conflict()
        }
    dataset.id in idsUsedExcept(dataset.subject) -> conflict()
    // No record of this subject exists, so a claim that is held belongs to another account.
    claim != GuestClaim.None && claimed != null -> conflict()
    else -> DataOutcome.Success(RetainedState(records + RetainedRecord(dataset, claim)))
  }
}

internal fun RetainedState.claiming(
    subject: String,
    claim: GuestClaim,
): DataOutcome<RetainedState> {
  if (recordOf(subject) == null) return invalid("No retained dataset to mark")
  val holder = claimed
  return if (holder != null && holder.dataset.subject != subject) {
    conflict()
  } else {
    DataOutcome.Success(replacing(subject) { it.copy(guestClaim = claim) })
  }
}

internal fun RetainedState.releasingClaim(subject: String): DataOutcome<RetainedState> =
    DataOutcome.Success(replacing(subject) { it.copy(guestClaim = GuestClaim.None) })

internal fun RetainedState.convergingTo(
    from: Dataset.Google,
    to: Dataset.Google,
): DataOutcome<RetainedState> {
  val record = recordOf(from.subject)
  return when {
    from.subject != to.subject || from.id == to.id ->
        invalid("Convergence needs two datasets of one subject")
    record == null -> invalid("No retained dataset to converge")
    record.eraseLocked -> erasePending()
    // The retry of a convergence that already took effect.
    record.dataset.id == to.id && record.convergedFrom == from.id -> DataOutcome.Success(this)
    // A former file still waiting for its delete must not be forgotten by a second move.
    record.convergedFrom != null -> conflict()
    record.dataset.id != from.id -> conflict()
    to.id in idsUsedExcept(from.subject) -> conflict()
    else ->
        DataOutcome.Success(
            replacing(from.subject) { it.copy(dataset = to, convergedFrom = from.id) }
        )
  }
}

internal fun RetainedState.clearingConvergedFrom(subject: String): DataOutcome<RetainedState> =
    DataOutcome.Success(replacing(subject) { it.copy(convergedFrom = null) })

internal fun RetainedState.markingGoogleErasePending(
    subject: String,
    plan: ErasePlan,
): DataOutcome<RetainedState> {
  val record = recordOf(subject) ?: return invalid("No retained dataset to mark")
  return when {
    // The reaction owns the finish of an intent; the two locks are exclusive.
    record.erasedElsewhere != null -> erasePending()
    // The first plan is the frozen set: a second run must not widen or replace it.
    record.googleErasePending != null -> DataOutcome.Success(this)
    else -> DataOutcome.Success(replacing(subject) { it.copy(googleErasePending = plan) })
  }
}

internal fun RetainedState.markingEraseRoomFreed(subject: String): DataOutcome<RetainedState> {
  val plan =
      recordOf(subject)?.googleErasePending ?: return invalid("No pending erase to mark room for")
  return if (plan.roomFreed) {
    DataOutcome.Success(this)
  } else {
    DataOutcome.Success(
        replacing(subject) { it.copy(googleErasePending = plan.copy(roomFreed = true)) }
    )
  }
}

/**
 * The state with the intent set, `null` when the request does not apply: no record, a record that
 * carries the erase marker, or one that neither is nor was any of [namedIds]. An intent that is
 * already there stays as it is.
 */
internal fun RetainedState.markingErasedElsewhere(
    subject: String,
    namedIds: Set<DatasetId>,
    device: String?,
): RetainedState? {
  val record = recordOf(subject)
  return when {
    record == null || record.googleErasePending != null -> null
    record.dataset.id !in namedIds && record.convergedFrom !in namedIds -> null
    record.erasedElsewhere != null -> this
    else -> replacing(subject) { it.copy(erasedElsewhere = ErasedElsewhereIntent(device)) }
  }
}

internal fun RetainedState.removing(
    subject: String,
    authority: ClearAuthority,
): DataOutcome<RetainedState> {
  val record = recordOf(subject)
  val allowed =
      when (authority) {
        ClearAuthority.ErasureCompleted,
        ClearAuthority.ErasureCompletedSilently -> record?.erasedElsewhere == null
        ClearAuthority.ErasedElsewhere -> record?.erasedElsewhere != null
        ClearAuthority.LocalErase -> record?.eraseLocked != true
      }
  return if (allowed) {
    DataOutcome.Success(copy(records = records.filterNot { it.dataset.subject == subject }))
  } else {
    erasePending()
  }
}
