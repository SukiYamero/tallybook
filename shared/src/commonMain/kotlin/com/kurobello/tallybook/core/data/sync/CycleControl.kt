package com.kurobello.tallybook.core.data.sync

/** What an operation outside the sync cycle needs from the dataset's coordinator. */
internal interface CycleControl {
  /**
   * Runs [block] while no sync cycle runs and none starts, so it can rewrite the dataset without a
   * cycle reading or publishing half of it.
   */
  suspend fun <T> exclusive(block: suspend () -> T): T

  /** Asks for a full cycle at once, as Back up now does, without waiting for it. */
  fun requestCycle()
}
