package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.toStatus
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.toOutcome
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlinx.coroutines.flow.StateFlow

/** What the Sync tools screen reads and runs; only a Google dataset has one. */
internal interface SyncToolsBackend {
  val status: StateFlow<SyncStatus>

  suspend fun localState(): LocalSyncSnapshot?

  suspend fun inspectDrive(): DriveReading

  /** A full cycle through the coordinator, which serializes it with every automatic one. */
  suspend fun backUpNow(): SyncStatus

  /**
   * Removes this dataset's sync files from Drive and nothing else, local state included, to
   * simulate the person deleting the app's hidden data.
   */
  suspend fun deleteDatasetDriveFiles(): DriveWipe
}

internal class GoogleSyncToolsBackend(
    private val coordinator: SyncCoordinator,
    private val stateStore: SyncStateStore,
    private val drive: OwnerDrive,
    private val inspector: ListingInspector,
) : SyncToolsBackend {
  override val status: StateFlow<SyncStatus>
    get() = coordinator.status

  override suspend fun localState(): LocalSyncSnapshot? = stateStore.readTransaction {
    current()?.let { state ->
      LocalSyncSnapshot(
          outbox = outboxSize(),
          verifiedBaseSuffix = state.verifiedBaseFileId?.takeLast(ID_SUFFIX),
          stagedKind = state.staged?.kind,
          pause = state.pause,
          compactionPhase = state.compactionPhase,
          lastPublishAt = state.lastPublishAt,
          appliedFiles = appliedFiles().size,
          quarantinedFiles = quarantined().size,
          cleanupPending = cleanupIds().size,
      )
    }
  }

  /** A read-only look: it takes a listing and analyzes it without pausing or writing anything. */
  override suspend fun inspectDrive(): DriveReading {
    if (stateStore.read() == null) return DriveReading.NoSyncState
    return when (val call = drive.call { list(it) }) {
      is DriveCall.NoToken -> DriveReading.Failed(call.error.toStatus().outcomeCode())
      is DriveCall.Completed ->
          when (val result = call.result) {
            is GoogleApiResult.Failure -> DriveReading.Failed(result.error.toStatus().outcomeCode())
            is GoogleApiResult.Success -> DriveReading.Inspected(inspect(result.value))
          }
    }
  }

  override suspend fun backUpNow(): SyncStatus = coordinator.backUpNow()

  override suspend fun deleteDatasetDriveFiles(): DriveWipe = drive.deleteDatasetFiles()

  private suspend fun inspect(listing: Listing) =
      inspectListing(
          listing = listing,
          owner = drive.owner.id,
          decision = inspector.decide(listing),
          applied = stateStore.readTransaction { appliedFiles().keys },
          quarantined = stateStore.readTransaction { quarantined().keys },
      )

  private fun SyncStatus.outcomeCode(): String = toOutcome().code

  private companion object {
    const val ID_SUFFIX = 4
  }
}
