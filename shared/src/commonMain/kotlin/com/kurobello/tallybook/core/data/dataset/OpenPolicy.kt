package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.flow.first

/** Decides whether a dataset may become a session; the controller asks inside its lock. */
fun interface OpenPolicy {
  /** The reason [dataset] must not open, or `null` when it may. */
  suspend fun refusal(dataset: Dataset): DataError?

  companion object {
    val AllowAll = OpenPolicy { null }
  }
}

/**
 * Keeps an account whose Google erasure is unfinished from ever opening again: its subject is gated
 * or its own record carries the marker or the erased-elsewhere intent. Every other account's
 * dataset is never refused for it, and an unreadable store refuses every Google dataset because it
 * cannot say whose marker is set.
 *
 * The guest is refused only while a record that an erase locks still holds the guest claim: that
 * copy is the account's data, about to be deleted, and must not become a guest the person can edit.
 * Whatever failed to release the claim leaves nothing open instead, and the erase's retry is what
 * opens the fresh guest.
 */
internal class ErasureOpenPolicy(
    private val retained: RetainedDatasetRepository,
    private val gate: ErasureGate,
) : OpenPolicy {
  override suspend fun refusal(dataset: Dataset): DataError? =
      when (dataset) {
        Dataset.Guest -> guestRefusal()
        is Dataset.Google ->
            if (gate.isHeld(dataset.subject)) {
              DataError.ErasePendingException()
            } else {
              when (val state = retained.state.first()) {
                is DataOutcome.Failure -> DataError.RetainedStoreUnreadable(state.error)
                is DataOutcome.Success ->
                    DataError.ErasePendingException().takeIf {
                      state.data.recordOf(dataset.subject)?.eraseLocked == true
                    }
              }
            }
      }

  private suspend fun guestRefusal(): DataError? =
      (retained.state.first() as? DataOutcome.Success)
          ?.data
          ?.claimed
          ?.takeIf { it.eraseLocked }
          ?.let { DataError.ErasePendingException() }
}
