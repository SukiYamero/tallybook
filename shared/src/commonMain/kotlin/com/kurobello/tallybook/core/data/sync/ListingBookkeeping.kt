package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ListingInput
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind

/**
 * The listing analysis input for [files] against this database's bookkeeping, for callers that have
 * no sync cycle around them (the private applies of a join). Reads in the caller's transaction, so
 * run it inside [SyncStateStore.readTransaction].
 */
internal fun SyncStateStore.listingInput(
    files: List<SyncFile>,
    datasetId: DatasetId,
): ListingInput {
  val state = checkNotNull(current()) { "The dataset has no sync state" }
  val applied = appliedFiles()
  return ListingInput(
      files = files,
      datasetId = datasetId,
      applied = applied.keys,
      quarantined = quarantined(),
      knownManifests =
          applied.filterValues { it == SyncFileKind.Base }.keys.associateWith(::baseManifest),
      lastKnownBases = state.lastKnownBases.toSet(),
      stagedFileId = state.staged?.fileId,
      maxFormatVersion = SYNC_FILE_FORMAT_VERSION,
  )
}
