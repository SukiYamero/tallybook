package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile

/**
 * Where a cycle that found a lower dataset's files asks for this dataset to converge into it. It
 * only asks, on every such cycle: the consumer conflates, and the cycle never closes or switches
 * the session itself.
 */
internal fun interface ConvergenceCheck {
  fun requested(winner: DatasetId)

  /** Whether the dataset's files need a newer app than this one, so waiting cannot help. */
  fun needsNewerApp(winner: DatasetId): Boolean = false

  /**
   * The files of the listing a cycle took, which hides every dataset an erase marker names. What
   * [needsNewerApp] answered for a winner that lost a file it was found on is stale. A cycle that
   * only checks for erase markers lists too but does not report; the next full cycle does.
   */
  fun listed(files: List<SyncFile>) {}

  companion object {
    val None = ConvergenceCheck {}
  }
}
