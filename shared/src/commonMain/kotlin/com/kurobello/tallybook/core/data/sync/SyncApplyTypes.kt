package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.time.Instant

/** A decoded file of the dataset, as the fetcher hands it to [SyncLocalStore.apply]. */
class ReceivedFile(val fileId: String, val kind: SyncFileKind, val envelope: SyncEnvelope) {
  init {
    require(kind == envelope.kind) { "The file kind does not match its envelope" }
  }
}

/**
 * The files of one apply commit, bases first. [covered] holds the IDs a received base's manifest
 * marks as applied without a download, with their kinds. [bound] is `StampBound.limit(serverTime)`.
 */
class ApplyBatch(
    val files: List<ReceivedFile>,
    val covered: Map<String, SyncFileKind>,
    val bound: Instant,
)

/**
 * What one [SyncLocalStore.apply] committed: aggregates the merge wrote, rows the repairs wrote.
 */
data class ApplyCommit(val written: Int, val repaired: Int)

/**
 * A received stamp is beyond the receive bound the fetcher already screened, so it is a bug or a
 * race on the server time: the apply rolls back (inside `DataError.Local`) and the caller reports
 * it as a merge invariant.
 */
class ReceiveBoundViolation : IllegalStateException("A received stamp is beyond the receive bound")
