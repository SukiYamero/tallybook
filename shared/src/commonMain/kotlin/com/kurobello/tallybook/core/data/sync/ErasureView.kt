package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.SyncFile

/**
 * What [Listing.hidingErased] took out of a listing: the readable erase [markers], the [strays]
 * (every file of a dataset a marker names) and the [unreadableMarkers], which name nothing and hide
 * nothing. The callers that act on an erase (the sweep, the erasure) read it; everyone else sees
 * the listing without it.
 */
data class ErasureView(
    val markers: List<SyncFile.EraseMarker>,
    val strays: List<SyncFile>,
    val unreadableMarkers: List<SyncFile.UnreadableMarker>,
) {
  val erasedIds: Set<DatasetId> = markers.flatMapTo(HashSet()) { it.datasetIds }

  fun names(id: DatasetId): Boolean = id in erasedIds

  /** The device of the newest marker naming [id]; ties go to the smallest file ID. */
  fun deviceFor(id: DatasetId): String? =
      markers
          .filter { id in it.datasetIds }
          .minWithOrNull(
              compareByDescending<SyncFile.EraseMarker> { it.erasedAt }.thenBy { it.fileId }
          )
          ?.device

  // Ids and device names identify a person's data and must not reach logs.
  override fun toString(): String =
      "ErasureView(markers=${markers.size}, strays=${strays.size}, " +
          "unreadableMarkers=${unreadableMarkers.size})"

  companion object {
    val Empty = ErasureView(emptyList(), emptyList(), emptyList())
  }
}

/**
 * The listing without the erase markers and without every file, of any class, whose dataset a
 * readable marker names; those files go to [Listing.erasure]. A file that names no dataset is never
 * hidden, and a listing without markers comes back unchanged. A corrupt marker names nothing, so it
 * hides nothing.
 */
fun Listing.hidingErased(): Listing {
  val markers = files.filterIsInstance<SyncFile.EraseMarker>()
  val unreadable = files.filterIsInstance<SyncFile.UnreadableMarker>()
  if (markers.isEmpty() && unreadable.isEmpty()) return this
  val named = markers.flatMapTo(HashSet()) { it.datasetIds }
  val (strays, kept) =
      files
          .filterNot { it is SyncFile.EraseMarker || it is SyncFile.UnreadableMarker }
          .partition { file -> file.namedDataset()?.let { it in named } == true }
  return copy(files = kept, erasure = ErasureView(markers, strays, unreadable))
}

/** The dataset a file names, even when the file itself cannot be read. */
internal fun SyncFile.namedDataset(): DatasetId? =
    when (this) {
      is SyncFile.Recognized -> datasetId
      is SyncFile.Unreadable -> datasetId
      is SyncFile.Unrecognized -> datasetId.takeIf { kindValue != ACCESS_CHECK_KIND }
      is SyncFile.EraseMarker,
      is SyncFile.UnreadableMarker -> null
    }

/** Any erase marker, readable or not, of any format version: nothing ever deletes one. */
internal fun SyncFile.isEraseMarkerFile(): Boolean =
    this is SyncFile.EraseMarker ||
        this is SyncFile.UnreadableMarker ||
        (this is SyncFile.Unrecognized && kindValue == ERASE_MARKER_KIND)
