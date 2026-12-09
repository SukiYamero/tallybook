package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.FileDeletion
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.deleteFiles
import com.kurobello.tallybook.core.data.sync.failureStatus
import com.kurobello.tallybook.core.data.sync.toStatus
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.toOutcome
import com.kurobello.tallybook.core.network.google.GoogleApiResult

/** What deleting a dataset's Drive files came to; [Failed] keeps how many were already gone. */
internal sealed interface DriveWipe {
  data class Deleted(val count: Int) : DriveWipe

  data class Failed(val outcome: String, val deleted: Int) : DriveWipe
}

/**
 * Deletes every Tallybook file of the owner's dataset, then every erase marker of the account (the
 * only code that ever deletes one), stopping at the first failure. Files of other datasets, and
 * files whose dataset this app cannot read, are left alone. It lists raw because the hiding listing
 * would not show the markers.
 */
internal suspend fun OwnerDrive.deleteDatasetFiles(): DriveWipe =
    when (val call = listingRaw()) {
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
      listing.files
          .filterIsInstance<SyncFile.Recognized>()
          .filter { it.datasetId == owner.id }
          .map { it.fileId }
  val markers = listing.files.filter { it.isEraseMarker() }.map { it.fileId }
  return when (val result = deleteFiles(own + markers)) {
    is FileDeletion.Done -> DriveWipe.Deleted(result.count)
    is FileDeletion.Failed -> DriveWipe.Failed(result.status.toOutcome().code, result.deleted)
  }
}

private fun SyncFile.isEraseMarker(): Boolean =
    this is SyncFile.EraseMarker ||
        this is SyncFile.UnreadableMarker ||
        (this is SyncFile.Unrecognized && kindValue == ERASE_MARKER_KIND)

internal fun DriveCall<*>.failureCode(): String? = failureStatus()?.toOutcome()?.code
