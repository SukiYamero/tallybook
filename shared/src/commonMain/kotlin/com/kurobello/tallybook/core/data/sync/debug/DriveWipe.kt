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
 * What wiping every Tallybook file of the account's folder came to. [remaining] is how many
 * Tallybook files a second listing still showed (expected 0), `null` when no listing could be read
 * to count them.
 */
internal data class AllFilesWipe(val deletion: DriveWipe, val remaining: Int?)

/**
 * Deletes every Tallybook file of the owner's dataset, then every erase marker of the account (the
 * only code that ever deletes one), stopping at the first failure. Files of other datasets, and
 * files whose dataset this app cannot read, are left alone. It lists raw because the hiding listing
 * would not show the markers.
 */
internal suspend fun OwnerDrive.deleteDatasetFiles(): DriveWipe =
    when (val read = readRawListing()) {
      is RawListing.Failed -> DriveWipe.Failed(read.outcome, 0)
      is RawListing.Listed -> deleteOwnFiles(read.listing)
    }

/**
 * Deletes every Tallybook file the account's folder lists, whatever dataset or kind it is, stopping
 * at the first failure, then lists again to count what is left. A listing drops files without a
 * `tallybookKind`, so a file another app left there is never deleted.
 */
internal suspend fun OwnerDrive.deleteEveryFile(): AllFilesWipe =
    when (val read = readRawListing()) {
      is RawListing.Failed -> AllFilesWipe(DriveWipe.Failed(read.outcome, 0), remaining = null)
      is RawListing.Listed -> {
        val deletion = deleteFiles(read.listing.files.map { it.fileId }).toWipe()
        val remaining = (readRawListing() as? RawListing.Listed)?.listing?.files?.size
        AllFilesWipe(deletion, remaining)
      }
    }

private sealed interface RawListing {
  data class Listed(val listing: Listing) : RawListing

  data class Failed(val outcome: String) : RawListing
}

private suspend fun OwnerDrive.readRawListing(): RawListing =
    when (val call = listingRaw()) {
      is DriveCall.NoToken -> RawListing.Failed(call.error.toStatus().toOutcome().code)
      is DriveCall.Completed ->
          when (val result = call.result) {
            is GoogleApiResult.Failure ->
                RawListing.Failed(result.error.toStatus().toOutcome().code)
            is GoogleApiResult.Success -> RawListing.Listed(result.value)
          }
    }

private suspend fun OwnerDrive.deleteOwnFiles(listing: Listing): DriveWipe {
  val own =
      listing.files
          .filterIsInstance<SyncFile.Recognized>()
          .filter { it.datasetId == owner.id }
          .map { it.fileId }
  val markers = listing.files.filter { it.isEraseMarker() }.map { it.fileId }
  return deleteFiles(own + markers).toWipe()
}

private fun FileDeletion.toWipe(): DriveWipe =
    when (this) {
      is FileDeletion.Done -> DriveWipe.Deleted(count)
      is FileDeletion.Failed -> DriveWipe.Failed(status.toOutcome().code, deleted)
    }

private fun SyncFile.isEraseMarker(): Boolean =
    this is SyncFile.EraseMarker ||
        this is SyncFile.UnreadableMarker ||
        (this is SyncFile.Unrecognized && kindValue == ERASE_MARKER_KIND)

internal fun DriveCall<*>.failureCode(): String? = failureStatus()?.toOutcome()?.code
