package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.hidingErased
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

  /** Plants one file of [kind] in the open dataset; every device that lists it reacts. */
  suspend fun uploadPoison(kind: PoisonKind): PoisonUpload

  /** Plants a valid erase marker naming [datasetId]; every device that lists it reacts. */
  suspend fun plantEraseMarker(datasetId: String): PoisonUpload

  /** Removes the files [poisonFiles] names: only those the debug uploads planted. */
  suspend fun deletePoisonFiles(): DriveWipe
}

internal class GoogleSyncToolsBackend(
    private val coordinator: SyncCoordinator,
    private val stateStore: SyncStateStore,
    private val drive: OwnerDrive,
    private val inspector: ListingInspector,
    private val readout: LocalReadout,
    private val poison: PoisonFiles,
) : SyncToolsBackend {
  override val status: StateFlow<SyncStatus>
    get() = coordinator.status

  override suspend fun localState(): LocalSyncSnapshot? {
    val hashPrefix = readout.hashPrefix()
    val rows = readout.rowCounts()
    return stateStore.readTransaction {
      current()?.let { state ->
        LocalSyncSnapshot(
            hashPrefix = hashPrefix,
            rows = rows,
            outbox = outboxSize(),
            verifiedBaseSuffix = state.verifiedBaseFileId?.takeLast(ID_SUFFIX),
            stagedKind = state.staged?.kind,
            pause = state.pause,
            compactionPhase = state.compactionPhase,
            lastPublishAt = state.lastPublishAt,
            appliedFiles = appliedFiles().size,
            quarantinedByReason = quarantined().values.groupingBy { it.code }.eachCount(),
            cleanupPending = cleanupIds().size,
        )
      }
    }
  }

  /**
   * A read-only look: it takes a listing and analyzes it without pausing or writing anything. The
   * files shown are the raw listing, markers included; the decision is the one the sync cycle would
   * reach, over the listing without the datasets a marker names.
   */
  override suspend fun inspectDrive(): DriveReading {
    if (stateStore.read() == null) return DriveReading.NoSyncState
    return when (val call = drive.listingRaw()) {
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

  override suspend fun uploadPoison(kind: PoisonKind): PoisonUpload = poison.upload(kind)

  override suspend fun plantEraseMarker(datasetId: String): PoisonUpload =
      poison.plantEraseMarker(datasetId)

  override suspend fun deletePoisonFiles(): DriveWipe = poison.delete()

  private suspend fun inspect(listing: Listing) =
      inspectListing(
          listing = listing,
          installation = InspectedInstallation(drive.owner.id, readout.node()),
          decision = inspector.decide(listing.hidingErased()),
          applied = stateStore.readTransaction { appliedFiles().keys },
          quarantined = stateStore.readTransaction { quarantined() },
      )

  private fun SyncStatus.outcomeCode(): String = toOutcome().code

  private companion object {
    const val ID_SUFFIX = 4
  }
}
