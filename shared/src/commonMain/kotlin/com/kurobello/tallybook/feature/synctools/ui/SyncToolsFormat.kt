package com.kurobello.tallybook.feature.synctools.ui

import com.kurobello.tallybook.core.data.sync.debug.DriveInspection
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.InspectedFile
import com.kurobello.tallybook.core.data.sync.debug.InspectedKind
import com.kurobello.tallybook.core.data.sync.debug.InspectedOwner
import com.kurobello.tallybook.core.data.sync.debug.InspectedState
import com.kurobello.tallybook.core.data.sync.debug.LocalSyncSnapshot
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsRun
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsUiState

private const val BYTES_PER_KIB = 1024L
private const val DECIMAL = 10L

/** The most file rows the screen lists; a Drive with more shows the count of the rest. */
internal const val MAX_FILE_ROWS = 60

/**
 * What two devices compare: the canonical hash prefix, the live rows by table and the outbox. Two
 * devices that have converged show the same hash and counts.
 */
internal fun readoutLines(local: LocalSyncSnapshot?): List<String> =
    if (local == null) {
      emptyList()
    } else {
      listOf(
          "Canonical hash: ${local.hashPrefix ?: "unavailable"}",
          local.rows?.let {
            "Rows: movimiento ${it.movimiento}, cuenta ${it.cuenta}, " +
                "categoria ${it.categoria}, etiqueta ${it.etiqueta}"
          } ?: "Rows: unavailable",
          "Outbox: ${local.outbox}",
      )
    }

internal fun localLines(local: LocalSyncSnapshot?): List<String> =
    if (local == null) {
      listOf("No sync state: the dataset has no association yet")
    } else {
      listOf(
          "Verified base: ${local.verifiedBaseSuffix?.let { "...$it" } ?: "none"}",
          "Staged file: ${local.stagedKind?.wireName ?: "none"}",
          "Pause: ${local.pause?.code ?: "none"}",
          "Compaction phase: ${local.compactionPhase.code}",
          "Last publish: ${local.lastPublishAt ?: "never"}",
          "Applied files: ${local.appliedFiles}",
          quarantineLine(local.quarantinedByReason),
          "Cleanup pending: ${local.cleanupPending}",
      )
    }

private fun quarantineLine(byReason: Map<String, Int>): String =
    "Quarantined files: ${byReason.values.sum()}" +
        byReason.entries
            .sortedBy { it.key }
            .joinToString(separator = "") { (reason, count) -> ", $reason $count" }

internal fun driveSummary(inspection: DriveInspection): List<String> {
  val files = inspection.files
  return listOf(
      "Listing: ${files.size} files, decision ${inspection.decision}",
      "Bases: own ${files.count(InspectedKind.Base, InspectedOwner.Own)}, " +
          "other ${files.count(InspectedKind.Base, InspectedOwner.Other)}",
      "Changes: own ${files.count(InspectedKind.Change, InspectedOwner.Own)}, " +
          "other ${files.count(InspectedKind.Change, InspectedOwner.Other)}",
      "To apply: ${inspection.toApply}, uncovered changes: ${inspection.uncoveredChanges}",
      "Applied foreign files: ${inspection.appliedForeign}",
      "Former-dataset files pending cleanup: ${inspection.absorbedFiles}",
      "Poison files: ${inspection.poisonFiles}",
  )
}

internal fun fileRow(file: InspectedFile): String =
    listOf(
            file.kind.label,
            file.owner.label,
            file.node.label,
            file.role.label,
            stateLabel(file),
            file.bytes?.let(::formatSize) ?: "size unknown",
            "...${file.idSuffix}",
        )
        .joinToString(" | ")

private fun stateLabel(file: InspectedFile): String =
    if (file.state == InspectedState.Quarantined) {
      "${file.state.label} (${file.quarantineCode})"
    } else {
      file.state.label
    }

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
      uiState.wipeArmed -> "Tap again to delete this dataset's Drive files and every erase marker"
      else -> "Delete this dataset's Drive files and every erase marker"
    }

internal fun wipeResult(wipe: DriveWipe): String =
    when (wipe) {
      is DriveWipe.Deleted -> "Last delete: ${wipe.count} files deleted"
      is DriveWipe.Failed ->
          "Last delete failed: ${wipe.outcome} (${wipe.deleted} files deleted first)"
    }
