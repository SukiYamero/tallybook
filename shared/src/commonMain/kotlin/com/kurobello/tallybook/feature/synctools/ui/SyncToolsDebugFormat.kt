package com.kurobello.tallybook.feature.synctools.ui

import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.data.sync.debug.PoisonUpload
import com.kurobello.tallybook.core.data.sync.debug.StoreReset
import com.kurobello.tallybook.core.data.sync.debug.label
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsRun
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsUiState

internal fun poisonDeleteLabel(uiState: SyncToolsUiState): String =
    when {
      uiState.running == SyncToolsRun.PoisonDelete -> "Deleting..."
      uiState.poisonDeleteArmed ->
          "Tap again to delete ${uiState.poisonFileCount} poison files from Drive"
      else -> "Delete poison files (${uiState.poisonFileCount} listed)"
    }

internal fun poisonUploadLabel(kind: PoisonKind?, uiState: SyncToolsUiState): String =
    if (uiState.running == SyncToolsRun.PoisonUpload) "Uploading..." else uploadText(kind)

private fun uploadText(kind: PoisonKind?): String =
    when (kind) {
      null -> "Plant an erase marker"
      PoisonKind.FutureStamp -> "Upload a future-stamped file"
      PoisonKind.NewerFormat -> "Upload a newer-format file"
      PoisonKind.UnreadableBase -> "Upload an unreadable base"
      PoisonKind.CorruptMarker -> "Plant a corrupt erase marker"
    }

internal fun poisonUploadResult(kind: PoisonKind?, result: PoisonUpload): String =
    when (result) {
      PoisonUpload.Uploaded -> "Last upload: ${uploadText(kind)}, done"
      is PoisonUpload.Failed -> "Last upload failed: ${uploadText(kind)} (${result.outcome})"
    }

/** Numbered steps read as "association step n"; the other checkpoints keep their log name. */
internal fun SyncCheckpoint.displayLabel(): String =
    when (this) {
      is SyncCheckpoint.AssociationStep -> "association step $step"
      is SyncCheckpoint.ErasureStep -> "erasure step $step"
      else -> label()
    }

internal fun accountStoreResetLabel(uiState: SyncToolsUiState): String =
    if (uiState.resetAccountStoreArmed) {
      "Tap again to discard an unreadable account store"
    } else {
      "Reset device account store"
    }

internal fun accountStoreResetResult(result: StoreReset): String =
    when (result) {
      StoreReset.Discarded -> "Last reset: the unreadable part was discarded"
      StoreReset.Readable -> "Last reset: the store is readable, nothing was changed"
      StoreReset.Failed -> "Last reset failed: the device file could not be written"
    }

internal fun poisonDeleteResult(wipe: DriveWipe): String =
    when (wipe) {
      is DriveWipe.Deleted -> "Last poison delete: ${wipe.count} files deleted"
      is DriveWipe.Failed ->
          "Last poison delete failed: ${wipe.outcome} (${wipe.deleted} files deleted first)"
    }

internal const val POISON_NOTE =
    "Poison files stay on Drive, and every device that lists one reacts to it, until " +
        "\"Delete poison files\" runs. It removes only the files these uploads planted."
