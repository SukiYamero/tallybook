package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.MAX_MARKER_IDS
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.network.google.toDriveProperties
import kotlin.time.Instant

/** What [ErasePlan.from] answers: the plan, or [TooManyDatasets]. */
sealed interface ErasePlanning

/** The datasets do not fit the one marker an erase writes, so nothing may start. */
data object TooManyDatasets : ErasePlanning

/**
 * The datasets one erase covers, decided before anything changes and persisted with the local
 * marker so a resume uses the same set: [frozenIds] are the only datasets it deletes, and a dataset
 * created afterwards has a new ID and is never touched. [markerFileId] is the pre-generated Drive
 * ID of the erase marker, which makes a retried create idempotent.
 */
data class ErasePlan(val frozenIds: Set<DatasetId>, val markerFileId: String) : ErasePlanning {
  init {
    require(frozenIds.size in 1..MAX_MARKER_IDS) { "A plan names 1 to $MAX_MARKER_IDS datasets" }
  }

  // The ids and the file ID identify a person's data and must not reach logs.
  override fun toString(): String = "ErasePlan(ids=${frozenIds.size})"

  companion object {
    /**
     * The plan over a raw [listing] (before markers are hidden): [ownIds], the dataset of every
     * file the listing shows whatever its class, and the datasets its readable markers name. The
     * guest never belongs to an account. Pure: [TooManyDatasets] when the ids do not fit one
     * marker.
     */
    fun from(listing: Listing, ownIds: Set<DatasetId>, markerFileId: String): ErasePlanning {
      require(ownIds.isNotEmpty()) { "An erase always covers its own dataset" }
      val ids = buildSet {
        addAll(ownIds)
        listing.files.forEach { file ->
          file.namedDataset()?.let(::add)
          if (file is SyncFile.EraseMarker) addAll(file.datasetIds)
        }
        remove(DatasetId.GUEST)
      }
      return if (ids.fitInOneMarker()) ErasePlan(ids, markerFileId) else TooManyDatasets
    }
  }
}

private val PROBE_TIME = Instant.fromEpochMilliseconds(1)

/** The marker's own writer decides, so the plan can never disagree with what Drive will take. */
private fun Set<DatasetId>.fitInOneMarker(): Boolean =
    isNotEmpty() &&
        size <= MAX_MARKER_IDS &&
        runCatching { EraseMarkerData(this, PROBE_TIME, device = null).toDriveProperties() }
            .isSuccess

/** Who erased and when, for the marker; the time is the fallback of Google's own clock. */
data class EraseStamp(val device: String?, val erasedAt: Instant) {
  // The device name identifies a person and must not reach logs.
  override fun toString(): String = "EraseStamp"
}
