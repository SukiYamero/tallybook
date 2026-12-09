package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiResult

/** What deleting a list of files came to; [Failed] keeps how many were deleted before it. */
internal sealed interface FileDeletion {
  data class Done(val count: Int) : FileDeletion

  data class Failed(val status: SyncStatus, val deleted: Int) : FileDeletion
}

/**
 * Deletes [ids] in order, stopping at the first failure; a file that is already gone counts as
 * deleted. [onDeleted] runs after each confirmed delete, before the next one starts.
 */
internal suspend fun OwnerDrive.deleteFiles(
    ids: List<String>,
    onDeleted: suspend (id: String) -> Unit = {},
): FileDeletion {
  var deleted = 0
  for (id in ids) {
    call { delete(it, id) }
        .failureStatus()
        ?.let {
          return FileDeletion.Failed(it, deleted)
        }
    deleted++
    onDeleted(id)
  }
  return FileDeletion.Done(deleted)
}

/** The status a failed call stops a pass with, `null` when the call succeeded. */
internal fun DriveCall<*>.failureStatus(): SyncStatus? =
    when (this) {
      is DriveCall.NoToken -> error.toStatus()
      is DriveCall.Completed -> (result as? GoogleApiResult.Failure)?.error?.toStatus()
    }
