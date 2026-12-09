package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Instant

/** The `appProperties` a created file carries; see the Drive layout in the backup README. */
data class SyncFileProperties(
    val kind: SyncFileKind,
    val datasetId: DatasetId,
    val node: String,
    val formatVersion: Int,
    val sha256: String,
    val contentHash: String?,
    val manifestSha256: String?,
    val supersedes: List<String>,
)

/**
 * [serverTime] is Google's clock at the end of the listing, `null` when no page reported it.
 * [erasure] is what [hidingErased] took out of [files]: empty for a raw listing.
 */
data class Listing(
    val files: List<SyncFile>,
    val serverTime: Instant?,
    val erasure: ErasureView = ErasureView.Empty,
) {
  // File IDs and dataset IDs must not reach logs through the data-class default.
  override fun toString(): String = "Listing(files=${files.size}, erasure=$erasure)"
}

/** Typed operations on the sync files of `appDataFolder`: HTTP and Drive only, no sync policy. */
internal interface SyncRemote {
  /** Every file with a `tallybookKind`, across all pages; one failed page fails the listing. */
  suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing>

  suspend fun generateIds(grant: DriveAccessGrant, count: Int): GoogleApiResult<List<String>>

  /** A retried create of an ID that already exists is `Conflict`; reconcile with [metadata]. */
  suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized>

  /**
   * Creates an erase marker: the same upload as [create] with the two-byte body `{}`. A retried
   * create of an existing ID is `Conflict`. A reply whose properties do not parse as a marker is
   * `InvalidResponse`. Throws [IllegalArgumentException] when [data] does not fit Drive's limits,
   * before any request is made.
   */
  suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker>

  /** `null` when the file does not exist. */
  suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?>

  /** A file larger than [maxBytes] is `InvalidResponse`. */
  suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray>

  /** A file that is already gone counts as deleted. */
  suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit>
}
