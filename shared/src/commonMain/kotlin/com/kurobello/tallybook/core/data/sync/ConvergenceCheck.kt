package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId

/**
 * Where a cycle that found a lower dataset's files asks for this dataset to converge into it. It
 * only asks, on every such cycle: the consumer conflates, and the cycle never closes or switches
 * the session itself.
 */
internal fun interface ConvergenceCheck {
  fun requested(winner: DatasetId)

  /** Whether the dataset's files need a newer app than this one, so waiting cannot help. */
  fun needsNewerApp(winner: DatasetId): Boolean = false

  companion object {
    val None = ConvergenceCheck {}
  }
}
