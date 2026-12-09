@file:Suppress("TooManyFunctions") // One pure transition per repository operation.

package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset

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
    existing?.googleErasePending == true -> erasePending()
    // The flags of a stored record are never re-armed or cleared by a repeated association.
    existing != null ->
        if (existing.dataset.id == dataset.id) {
          DataOutcome.Success(copy(lastActive = dataset.subject))
        } else {
          conflict()
        }
    dataset.id in idsUsedExcept(dataset.subject) -> conflict()
    // No record of this subject exists, so a claim that is held belongs to another account.
    claim != GuestClaim.None && claimed != null -> conflict()
    else ->
        DataOutcome.Success(
            RetainedState(records + RetainedRecord(dataset, claim), dataset.subject)
        )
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
    record.googleErasePending -> erasePending()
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

internal fun RetainedState.activating(subject: String?): DataOutcome<RetainedState> =
    if (subject != null && recordOf(subject) == null) {
      invalid("The last active subject has no record")
    } else {
      DataOutcome.Success(copy(lastActive = subject))
    }

internal fun RetainedState.markingGoogleErasePending(subject: String): DataOutcome<RetainedState> =
    if (recordOf(subject) == null) {
      invalid("No retained dataset to mark")
    } else {
      DataOutcome.Success(replacing(subject) { it.copy(googleErasePending = true) })
    }

internal fun RetainedState.removing(
    subject: String,
    authority: ClearAuthority,
): DataOutcome<RetainedState> =
    if (
        recordOf(subject)?.googleErasePending == true &&
            authority != ClearAuthority.ErasureCompleted
    ) {
      erasePending()
    } else {
      DataOutcome.Success(
          RetainedState(
              records = records.filterNot { it.dataset.subject == subject },
              lastActive = lastActive.takeUnless { it == subject },
          )
      )
    }
