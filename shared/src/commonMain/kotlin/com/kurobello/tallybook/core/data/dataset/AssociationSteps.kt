package com.kurobello.tallybook.core.data.dataset

private const val MOVE_FIRST = 1
private const val MOVE_LAST = 6
private const val JOIN_FIRST = 11
private const val JOIN_LAST = 17
private const val CONVERGE_FIRST = 21
private const val CONVERGE_LAST = 27

/**
 * The `SyncCheckpoint.AssociationStep` numbers of each association operation. The ranges never
 * overlap, so a test or a debug delay names one step of one operation without ambiguity.
 */
internal object AssociationSteps {
  /** Moving the guest data into a new dataset. */
  val MOVE = MOVE_FIRST..MOVE_LAST

  /** Joining the account's existing dataset. */
  val JOIN = JOIN_FIRST..JOIN_LAST

  /** Converging two datasets of one account. */
  val CONVERGE = CONVERGE_FIRST..CONVERGE_LAST
}
