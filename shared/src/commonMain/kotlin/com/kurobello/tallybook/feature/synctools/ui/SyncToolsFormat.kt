package com.kurobello.tallybook.feature.synctools.ui

import com.kurobello.tallybook.core.data.sync.debug.DriveInspection
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.InspectedFile
import com.kurobello.tallybook.core.data.sync.debug.InspectedKind
import com.kurobello.tallybook.core.data.sync.debug.InspectedOwner
import com.kurobello.tallybook.core.data.sync.debug.LocalSyncSnapshot
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsRun
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsUiState

private const val BYTES_PER_KIB = 1024L
private const val DECIMAL = 10L

/** The most file rows the screen lists; a Drive with more shows the count of the rest. */
internal const val MAX_FILE_ROWS = 60

internal fun localLines(local: LocalSyncSnapshot?): List<String> =
    if (local == null) {
      listOf("No sync state: the dataset has no association yet")
    } else {
      listOf(
          "Outbox: ${local.outbox}",
          "Verified base: ${local.verifiedBaseSuffix?.let { "...$it" } ?: "none"}",
          "Staged file: ${local.stagedKind?.wireName ?: "none"}",
          "Pause: ${local.pause?.code ?: "none"}",
          "Compaction phase: ${local.compactionPhase.code}",
          "Last publish: ${local.lastPublishAt ?: "never"}",
          "Applied files: ${local.appliedFiles}",
          "Quarantined files: ${local.quarantinedFiles}",
          "Cleanup pending: ${local.cleanupPending}",
      )
    }

internal fun driveSummary(inspection: DriveInspection): List<String> {
  val files = inspection.files
  return listOf(
      "Listing: ${files.size} files, decision ${inspection.decision}",
      "Bases: own ${files.count(InspectedKind.Base, InspectedOwner.Own)}, " +
          "other ${files.count(InspectedKind.Base, InspectedOwner.Other)}",
      "Changes: own ${files.count(InspectedKind.Change, InspectedOwner.Own)}, " +
          "other ${files.count(InspectedKind.Change, InspectedOwner.Other)}",
      "To apply: ${inspection.toApply}, uncovered changes: ${inspection.uncoveredChanges}",
  )
}

internal fun fileRow(file: InspectedFile): String =
    listOf(
            file.kind.label,
            file.owner.label,
            file.role.label,
            file.state.label,
            file.bytes?.let(::formatSize) ?: "size unknown",
            "...${file.idSuffix}",
        )
        .joinToString(" | ")

internal fun formatSize(bytes: Long): String =
    if (bytes < BYTES_PER_KIB) {
      "$bytes B"
    } else {
      "${bytes / BYTES_PER_KIB}.${bytes % BYTES_PER_KIB * DECIMAL / BYTES_PER_KIB} KiB"
    }

private fun List<InspectedFile>.count(kind: InspectedKind, owner: InspectedOwner): Int = count {
  it.kind == kind && it.owner == owner
}

internal fun wipeLabel(uiState: SyncToolsUiState): String =
    when {
      uiState.running == SyncToolsRun.Wipe -> "Deleting..."
      uiState.wipeArmed -> "Tap again to delete this dataset's Drive files"
      else -> "Delete this dataset's Drive files"
    }

internal fun wipeResult(wipe: DriveWipe): String =
    when (wipe) {
      is DriveWipe.Deleted -> "Last delete: ${wipe.count} files deleted"
      is DriveWipe.Failed ->
          "Last delete failed: ${wipe.outcome} (${wipe.deleted} files deleted first)"
    }
