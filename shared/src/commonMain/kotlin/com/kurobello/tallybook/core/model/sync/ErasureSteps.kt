package com.kurobello.tallybook.core.model.sync

/**
 * The persisted steps of a Google account erasure, in the order the erasing device reaches them.
 * Checkpoints are always built from these constants: a kill armed at a number and the step that
 * reaches it must never drift apart.
 */
object ErasureSteps {
  const val Persisted = 1
  const val SessionClosed = 2
  const val GuestCopyErased = 3
  const val DriveMarker = 4
  const val FirstDelete = 5
  const val DriveClean = 6
  const val LocalFiles = 7
  const val RecordCleared = 8
  const val SignedOut = 9

  val All: List<Int> =
      listOf(
          Persisted,
          SessionClosed,
          GuestCopyErased,
          DriveMarker,
          FirstDelete,
          DriveClean,
          LocalFiles,
          RecordCleared,
          SignedOut,
      )

  fun checkpoint(step: Int): SyncCheckpoint = SyncCheckpoint.ErasureStep(step)
}
