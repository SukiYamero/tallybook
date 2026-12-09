package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.toStatus
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.toOutcome
import com.kurobello.tallybook.core.network.google.GoogleApiResult

/** What deleting a dataset's Drive files came to; [Failed] keeps how many were already gone. */
internal sealed interface DriveWipe {
  data class Deleted(val count: Int) : DriveWipe

  data class Failed(val outcome: String, val deleted: Int) : DriveWipe
}

/**
 * Deletes every Tallybook file of the owner's dataset, stopping at the first failure. Files of
 * other datasets, and files whose dataset this app cannot read, are left alone.
 */
internal suspend fun OwnerDrive.deleteDatasetFiles(): DriveWipe =
    when (val call = call { list(it) }) {
      is DriveCall.NoToken -> DriveWipe.Failed(call.error.toStatus().toOutcome().code, 0)
      is DriveCall.Completed ->
          when (val result = call.result) {
            is GoogleApiResult.Failure ->
                DriveWipe.Failed(result.error.toStatus().toOutcome().code, 0)
            is GoogleApiResult.Success -> deleteOwnFiles(result.value)
          }
    }

private suspend fun OwnerDrive.deleteOwnFiles(listing: Listing): DriveWipe {
  val own =
      listing.files.filterIsInstance<SyncFile.Recognized>().filter { it.datasetId == owner.id }
  var deleted = 0
  var failure: String? = null
  for (file in own) {
    failure = call { delete(it, file.fileId) }.failureCode()
    if (failure != null) break
    deleted++
  }
  return failure?.let { DriveWipe.Failed(it, deleted) } ?: DriveWipe.Deleted(deleted)
}

private fun DriveCall<Unit>.failureCode(): String? =
    when (this) {
      is DriveCall.NoToken -> error.toStatus().toOutcome().code
      is DriveCall.Completed ->
          (result as? GoogleApiResult.Failure)?.error?.toStatus()?.toOutcome()?.code
    }
