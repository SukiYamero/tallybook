package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiResult

/** The most delete requests one cycle spends on strays, so a large leftover cannot stall it. */
internal const val MAX_STRAY_DELETES = 20

/**
 * Removes, best effort, the files of datasets an erase marker names: an upload that raced the erase
 * can land after the erasing device's last check, and nothing hides it from Drive itself. The
 * authority is a readable marker alone, so it only ever deletes what [ErasureView.strays] holds;
 * never a marker of any version, which every device needs to find, and never a file that names no
 * dataset or an access check, which only an erasure deletes.
 *
 * A failed delete never changes a cycle's status; the file stays in the next listing's strays and
 * is tried again then. The attempt budget is per cycle ([startCycle]), shared by every listing the
 * cycle takes.
 */
internal class StraySweeper(private val telemetry: SyncTelemetry) {
  private val attempted = mutableSetOf<String>()

  fun startCycle() = attempted.clear()

  suspend fun sweep(drive: OwnerDrive, erasure: ErasureView) {
    val doomed =
        erasure.strays
            .filter { it.fileId !in attempted && it.isSweepable() }
            .sortedBy { if (it.isBase()) 0 else 1 }
            .take(MAX_STRAY_DELETES - attempted.size)
    var removed = 0
    for (file in doomed) {
      attempted += file.fileId
      when (val call = drive.call { delete(it, file.fileId) }) {
        is DriveCall.NoToken -> break
        is DriveCall.Completed -> if (call.result is GoogleApiResult.Success) removed++
      }
    }
    if (removed > 0) {
      telemetry.event(
          SyncReport(
              SyncEventKey.ERASE_STRAY_REMOVED,
              counts = mapOf(SyncCountKey.FILES to removed),
          )
      )
    }
  }

  // A newer app's marker may carry a datasetId; an older build must still never delete it.
  private fun SyncFile.isSweepable(): Boolean =
      !(this is SyncFile.Unrecognized && kindValue == ERASE_MARKER_KIND)

  private fun SyncFile.isBase(): Boolean =
      (this is SyncFile.Recognized && kind == SyncFileKind.Base) ||
          (this is SyncFile.Unreadable && kind == SyncFileKind.Base)
}
