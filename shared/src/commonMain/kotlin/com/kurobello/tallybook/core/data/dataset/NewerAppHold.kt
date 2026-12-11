package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The winner whose files a convergence stopped on because they need a newer app, with the files the
 * finding was made from. It stands until a run builds or reads other permanent news about them, or
 * until a listing ([listed]) lacks one of those files or shows another base: a compaction or an
 * erase may have left something readable or nothing. A change file that only appears next to them
 * does not end it, because every edit of the newer device adds one and each end would run a
 * convergence that fails the same way.
 */
internal class NewerAppHold {
  private class Held(val winner: DatasetId, val files: TargetFiles)

  private val held = MutableStateFlow<Held?>(null)

  fun winner(): DatasetId? = held.value?.winner

  fun hold(winner: DatasetId, files: TargetFiles) {
    held.value = Held(winner, files)
  }

  fun clear() {
    held.value = null
  }

  /** Ends the finding when [listing], one a cycle took anyway, no longer shows its files. */
  fun listed(listing: List<SyncFile>) {
    val current = held.value ?: return
    if (!current.files.stillHolds(listing.filesOf(current.winner))) {
      held.compareAndSet(current, null)
    }
  }
}
