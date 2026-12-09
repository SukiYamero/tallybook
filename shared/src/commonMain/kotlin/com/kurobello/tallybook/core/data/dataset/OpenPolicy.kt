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
 * or its own record carries the marker or the erased-elsewhere intent. The guest and every other
 * account's dataset are never refused for it, and an unreadable store refuses every Google dataset
 * because it cannot say whose marker is set.
 */
internal class ErasureOpenPolicy(
    private val retained: RetainedDatasetRepository,
    private val gate: ErasureGate,
) : OpenPolicy {
  override suspend fun refusal(dataset: Dataset): DataError? =
      when (dataset) {
        Dataset.Guest -> null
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
}
