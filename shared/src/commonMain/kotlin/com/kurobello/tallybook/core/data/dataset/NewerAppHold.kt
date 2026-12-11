package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The winner whose files a convergence stopped on because they need a newer app, with the IDs of
 * the files the finding was made from. It stands until a run builds or reads other permanent news
 * about them, or until a listing ([listed]) shows that the files are gone or changed: a different
 * base or change may be readable, and an erased or replaced winner has nothing left to wait for.
 */
internal class NewerAppHold {
  val winner: StateFlow<DatasetId?>
    field = MutableStateFlow<DatasetId?>(null)

  // Written before [winner], so a reader that sees the winner sees the files it stands on.
  private val files = MutableStateFlow<Set<String>>(emptySet())

  fun hold(winner: DatasetId, files: Set<String>) {
    this.files.value = files
    this.winner.value = winner
  }

  fun clear() {
    winner.value = null
  }

  /** Ends the finding when [listing], one a cycle took anyway, no longer shows its files. */
  fun listed(listing: List<SyncFile>) {
    val held = winner.value ?: return
    val now = filesOf(listing, held)
    if (now.isEmpty() || now != files.value) winner.compareAndSet(held, null)
  }

  companion object {
    /** The IDs of the listed files that name [dataset], whatever their kind or state. */
    fun filesOf(listing: List<SyncFile>, dataset: DatasetId): Set<String> =
        listing.filter { it.names(dataset) }.mapTo(mutableSetOf()) { it.fileId }

    private fun SyncFile.names(dataset: DatasetId): Boolean =
        when (this) {
          is SyncFile.Recognized -> datasetId == dataset
          is SyncFile.Unrecognized -> datasetId == dataset
          is SyncFile.Unreadable -> datasetId == dataset
          is SyncFile.EraseMarker,
          is SyncFile.UnreadableMarker -> false
        }
  }
}
