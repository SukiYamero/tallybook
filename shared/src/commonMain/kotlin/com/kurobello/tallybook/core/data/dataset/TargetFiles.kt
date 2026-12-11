package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.namedDataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind

/** The IDs of one dataset's files in a listing, and which of them are bases. */
internal class TargetFiles(val ids: Set<String>, val bases: Set<String>) {
  /**
   * Whether a listing that now shows [listed] still has every file of this one and no base it
   * lacks. A file that only appears next to them is an edit of the newer device, which must not end
   * a finding about the files; a missing file or another base is a compaction or an erase, after
   * which the dataset may be readable.
   */
  fun stillHolds(listed: TargetFiles): Boolean =
      ids.isNotEmpty() && listed.ids.containsAll(ids) && bases.containsAll(listed.bases)
}

/** The files of [dataset] in this listing, whatever their kind or state. */
internal fun List<SyncFile>.filesOf(dataset: DatasetId): TargetFiles {
  val named = filter { it.namedDataset() == dataset }
  return TargetFiles(
      ids = named.mapTo(mutableSetOf()) { it.fileId },
      bases = named.filter { it.isBase() }.mapTo(mutableSetOf()) { it.fileId },
  )
}

private fun SyncFile.isBase(): Boolean =
    when (this) {
      is SyncFile.Recognized -> kind == SyncFileKind.Base
      is SyncFile.Unreadable -> kind == SyncFileKind.Base
      is SyncFile.Unrecognized -> kindValue == SyncFileKind.Base.wireName
      is SyncFile.EraseMarker,
      is SyncFile.UnreadableMarker -> false
    }
