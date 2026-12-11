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
 * marker so a resume uses the same set. Its marker names [frozenIds], and no others. [namedBefore]
 * are datasets an earlier erase's marker already names whose files are still listed: they are
 * strays this erase deletes too, but they are not named again, so the ids of old erases never count
 * against the marker's cap. A dataset created afterwards has a new ID and is never touched.
 * [markerFileId] is the pre-generated Drive ID of the erase marker, which makes a retried create
 * idempotent. [roomFreed] says the one change file a full Drive allows to be deleted before the
 * marker was already used, so a resume never frees another.
 */
data class ErasePlan(
    val frozenIds: Set<DatasetId>,
    val markerFileId: String,
    val namedBefore: Set<DatasetId> = emptySet(),
    val roomFreed: Boolean = false,
) : ErasePlanning {
  init {
    require(frozenIds.size in 1..MAX_MARKER_IDS) { "A plan names 1 to $MAX_MARKER_IDS datasets" }
    require(frozenIds.none { it in namedBefore }) { "A dataset is named by this erase or before" }
  }

  /** Every dataset whose files this erase deletes, and the only ones. */
  val deletableIds: Set<DatasetId>
    get() = frozenIds + namedBefore

  // The ids and the file ID identify a person's data and must not reach logs.
  override fun toString(): String = "ErasePlan(ids=${frozenIds.size}, before=${namedBefore.size})"

  companion object {
    /**
     * The plan over a raw [listing] (before markers are hidden): [ownIds] and the dataset of every
     * file the listing shows whatever its class, less what a readable marker already names. The
     * guest never belongs to an account. When [ownIds] are all named already, the marker names them
     * again: an erase always writes its own. Pure: [TooManyDatasets] when the new ids do not fit
     * one marker.
     */
    fun from(listing: Listing, ownIds: Set<DatasetId>, markerFileId: String): ErasePlanning {
      require(ownIds.isNotEmpty()) { "An erase always covers its own dataset" }
      val named =
          listing.files.filterIsInstance<SyncFile.EraseMarker>().flatMapTo(HashSet()) {
            it.datasetIds
          }
      val listed = listing.files.mapNotNullTo(HashSet()) { it.namedDataset() } - DatasetId.GUEST
      val own = ownIds - DatasetId.GUEST
      val fresh = (own + listed - named).ifEmpty { own }
      val earlier = (listed intersect named) - fresh
      return if (fresh.fitInOneMarker()) ErasePlan(fresh, markerFileId, earlier)
      else TooManyDatasets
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
