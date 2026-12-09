package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncEncodeResult
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.debugPoisonProperties
import com.kurobello.tallybook.core.network.google.toDriveProperties
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The files that make a device quarantine, pause or stop, planted to test those paths. */
internal enum class PoisonKind(val code: String) {
  /** A change whose stamp is above `StampBound.limit`: quarantined, then released by time. */
  FutureStamp("future_stamp"),

  /** A change in a format this app does not read: every device pauses with "Update the app". */
  NewerFormat("newer_format"),

  /** A base without `sha256`, which the listing reports as an unreadable base. */
  UnreadableBase("unreadable_base"),

  /** An erase marker whose `idCount` is 99: it names nothing, so nothing is hidden or erased. */
  CorruptMarker("corrupt_marker"),
}

internal sealed interface PoisonUpload {
  data object Uploaded : PoisonUpload

  data class Failed(val outcome: String) : PoisonUpload
}

/** How far ahead of Google's time the future-stamped file is: past the 15-minute receive bound. */
private val FUTURE_OFFSET = 30.minutes
private const val NODE_BYTES = 8
private const val NAME_BYTES = 3
private const val PLACEHOLDER_HASH =
    "0000000000000000000000000000000000000000000000000000000000000000"

/**
 * The listed files "Delete poison files" removes: only those the debug uploads marked. On a shared
 * account an unrecognized or quarantined file may be a newer app's real data, so nothing is deleted
 * on what it looks like. The listing is raw: the hiding one would drop the planted markers.
 */
internal fun Listing.poisonFiles(): List<SyncFile> = files.filter { it.debugPoison }

/**
 * Plants poison files in the open dataset and removes them again, as a foreign installation would
 * leave them. Every file goes through [rawCreate], the transport call that takes arbitrary
 * properties, because only it can add the marker [delete] looks for.
 */
internal class PoisonFiles(
    private val drive: OwnerDrive,
    private val codec: SyncCodec,
    private val rawCreate:
        suspend (DriveAccessGrant, String, Map<String, String>, ByteArray) -> GoogleApiResult<Unit>,
    private val now: () -> Instant = { Clock.System.now() },
    private val random: Random = Random.Default,
) {

  suspend fun upload(kind: PoisonKind): PoisonUpload =
      when (val planned = plan(kind)) {
        is Outcome.Failure -> PoisonUpload.Failed(planned.code)
        is Outcome.Value -> place(planned.value)
      }

  /**
   * Plants a valid erase marker naming [rawDatasetId], so every device that lists it treats that
   * dataset as erased. A text that is not a dataset ID, or is the guest's, plants nothing.
   */
  suspend fun plantEraseMarker(rawDatasetId: String): PoisonUpload {
    val named =
        DatasetId.parse(rawDatasetId.trim())?.takeIf { it != DatasetId.GUEST }
            ?: return PoisonUpload.Failed(INVALID_DATASET_ID)
    return place(PlantedFile(drive.eraseMarkerProperties(named, now()), MARKER_BODY))
  }

  /** Removes every [poisonFiles] entry of the listing, stopping at the first failure. */
  suspend fun delete(): DriveWipe =
      when (val listed = drive.listingRaw().outcome()) {
        is Outcome.Failure -> DriveWipe.Failed(listed.code, 0)
        is Outcome.Value -> deleteAll(listed.value.poisonFiles())
      }

  private suspend fun deleteAll(files: List<SyncFile>): DriveWipe {
    var deleted = 0
    for (file in files) {
      val failure = drive.call { delete(it, file.fileId) }.failureCode()
      if (failure != null) return DriveWipe.Failed(failure, deleted)
      deleted++
    }
    return DriveWipe.Deleted(deleted)
  }

  private suspend fun plan(kind: PoisonKind): Outcome<PlantedFile> =
      when (kind) {
        PoisonKind.FutureStamp -> futureStamped()
        PoisonKind.NewerFormat -> encode(emptyEnvelope(now()), SyncFileKind.Change, VERSION_AHEAD)
        PoisonKind.UnreadableBase ->
            encode(emptyEnvelope(now()), SyncFileKind.Base, withoutSha256 = true)
        PoisonKind.CorruptMarker ->
            Outcome.Value(
                PlantedFile(
                    drive.eraseMarkerProperties(drive.owner.id, now()) +
                        (ID_COUNT_KEY to CORRUPT_ID_COUNT),
                    MARKER_BODY,
                )
            )
      }

  /** Stamped ahead of Google's clock, from a listing, not of this device's. */
  private suspend fun futureStamped(): Outcome<PlantedFile> {
    val serverTime =
        (drive.listingRaw().outcome() as? Outcome.Value<Listing>)?.value?.serverTime
            ?: return Outcome.Failure(NO_TIME)
    val node = random.hex(NODE_BYTES)
    val stamp =
        ChangeStamp.of(
            epochMillis = (serverTime + FUTURE_OFFSET).toEpochMilliseconds(),
            counter = 0,
            node = node,
        )
    val tag = "debug-future-${random.hex(NAME_BYTES)}"
    val tagRow =
        EtiquetaRow(
            id = tag,
            nombre = tag,
            descripcion = null,
            createdAt = serverTime.toString(),
            updatedAt = stamp.value,
            deletedAt = null,
        )
    val envelope = emptyEnvelope(serverTime, node, listOf(SyncAggregate.of(tagRow)))
    return encode(envelope, SyncFileKind.Change, SYNC_FILE_FORMAT_VERSION)
  }

  private fun emptyEnvelope(
      createdAt: Instant,
      node: String = random.hex(NODE_BYTES),
      aggregates: List<SyncAggregate> = emptyList(),
  ) =
      SyncEnvelope(
          schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
          datasetId = drive.owner.id,
          ownerSubject = drive.owner.subject,
          node = node,
          createdAt = createdAt,
          aggregates = aggregates,
      )

  private fun encode(
      envelope: SyncEnvelope,
      kind: SyncFileKind,
      formatVersion: Int = SYNC_FILE_FORMAT_VERSION,
      withoutSha256: Boolean = false,
  ): Outcome<PlantedFile> =
      when (val encoded = codec.encode(envelope)) {
        is SyncEncodeResult.Encoded -> {
          val typed =
              SyncFileProperties(
                      kind = kind,
                      datasetId = envelope.datasetId,
                      node = envelope.node,
                      formatVersion = formatVersion,
                      sha256 = encoded.digests.sha256,
                      contentHash = PLACEHOLDER_HASH.takeIf { kind == SyncFileKind.Base },
                      manifestSha256 = PLACEHOLDER_HASH.takeIf { kind == SyncFileKind.Base },
                      supersedes = emptyList(),
                  )
                  .toDriveProperties()
          val properties =
              (if (withoutSha256) typed - SHA256_KEY else typed) + debugPoisonProperties
          Outcome.Value(PlantedFile(properties, encoded.bytes))
        }
        else -> Outcome.Failure(ENCODE)
      }

  private suspend fun place(file: PlantedFile): PoisonUpload =
      when (val ids = drive.call { generateIds(it, 1) }.outcome()) {
        is Outcome.Failure -> PoisonUpload.Failed(ids.code)
        is Outcome.Value -> {
          val id = ids.value.single()
          val created = drive.call { rawCreate(it, id, file.properties, file.bytes) }
          created.failureCode()?.let(PoisonUpload::Failed) ?: PoisonUpload.Uploaded
        }
      }

  /** [properties] are the final `appProperties`, the planted-file marker included. */
  private class PlantedFile(val properties: Map<String, String>, val bytes: ByteArray)

  private sealed interface Outcome<out T> {
    class Value<T>(val value: T) : Outcome<T>

    class Failure(val code: String) : Outcome<Nothing>
  }

  private fun <T> DriveCall<T>.outcome(): Outcome<T> =
      when (this) {
        is DriveCall.NoToken -> Outcome.Failure(failureCode().orEmpty())
        is DriveCall.Completed ->
            when (val answer = result) {
              is GoogleApiResult.Success -> Outcome.Value(answer.value)
              is GoogleApiResult.Failure -> Outcome.Failure(failureCode().orEmpty())
            }
      }

  private companion object {
    const val VERSION_AHEAD = SYNC_FILE_FORMAT_VERSION + 1
    const val SHA256_KEY = "sha256"
    const val ID_COUNT_KEY = "idCount"
    const val CORRUPT_ID_COUNT = "99"
    const val INVALID_DATASET_ID = "invalid_dataset_id"
    val MARKER_BODY = "{}".encodeToByteArray()
    const val NO_TIME = "no_server_time"
    const val ENCODE = "encode_failed"
  }
}

private fun Random.hex(bytes: Int): String =
    nextBytes(bytes).joinToString("") { it.toUByte().toString(HEX_RADIX).padStart(2, '0') }

private const val HEX_RADIX = 16

/** Stamped with Google's time when a listing gives it, like a real erase, else with [fallback]. */
private suspend fun OwnerDrive.eraseMarkerProperties(
    named: DatasetId,
    fallback: Instant,
): Map<String, String> {
  val listed = (listingRaw() as? DriveCall.Completed)?.result as? GoogleApiResult.Success
  val erasedAt = listed?.value?.serverTime ?: fallback
  return EraseMarkerData(setOf(named), erasedAt, device = null).toDriveProperties() +
      debugPoisonProperties
}
