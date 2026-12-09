package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId

/** What a device with no dataset yet finds in Drive. */
sealed interface JoinTarget {
  /** No Tallybook file: the device creates the dataset. */
  data object Empty : JoinTarget

  /** A file this app cannot read: nothing is joined until the app is updated. */
  data object UpdateRequired : JoinTarget

  /** A base that cannot be read, or nothing but unreadable files: the device cannot join. */
  data object Unreadable : JoinTarget

  /** The dataset to adopt: the lowest ID among the recognized files, as convergence would pick. */
  data class Dataset(val id: DatasetId) : JoinTarget
}

/**
 * The short-lived access-check file and the erase markers are not dataset files, so they never make
 * a listing non-empty. A listing of only markers is [JoinTarget.Empty], so a call site that forgot
 * to hide the datasets a marker names still fails safe.
 */
fun joinTarget(files: List<SyncFile>, maxFormatVersion: Int): JoinTarget {
  val relevant = files.filterNot {
    (it is SyncFile.Unrecognized && it.kindValue == ACCESS_CHECK_KIND) ||
        it is SyncFile.EraseMarker ||
        it is SyncFile.UnreadableMarker
  }
  val recognized = relevant.filterIsInstance<SyncFile.Recognized>()
  return when {
    relevant.isEmpty() -> JoinTarget.Empty
    relevant.any { it.requiresNewerApp(maxFormatVersion) } -> JoinTarget.UpdateRequired
    relevant.any { it is SyncFile.Unreadable && it.isBase() } || recognized.isEmpty() ->
        JoinTarget.Unreadable
    else -> JoinTarget.Dataset(recognized.minOf { it.datasetId })
  }
}
