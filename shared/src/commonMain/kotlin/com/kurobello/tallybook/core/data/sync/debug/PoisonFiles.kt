package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncEncodeResult
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiResult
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

/** The quarantine reasons whose files "Delete poison files" removes; the others are good files. */
private val DeletableQuarantine =
    setOf(QuarantineReason.FutureStamp, QuarantineReason.DecodeFailed, QuarantineReason.WrongOwner)

/**
 * The listed files "Delete poison files" removes: every file this app cannot recognize or read, and
 * every recognized one this database quarantined as a future stamp, a failed decode or another
 * owner's. A good change, base or protection base is never among them.
 */
internal fun Listing.poisonFiles(quarantined: Map<String, QuarantineReason>): List<SyncFile> =
    files.filter {
      it.isPoison(quarantined[it.fileId])
    }

private fun SyncFile.isPoison(quarantine: QuarantineReason?): Boolean =
    when (this) {
      is SyncFile.Unrecognized -> kindValue != ACCESS_CHECK_KIND
      is SyncFile.Unreadable -> true
      is SyncFile.Recognized -> quarantine != null && quarantine in DeletableQuarantine
    }

/**
 * Plants poison files in the open dataset and removes them again, as a foreign installation would
 * leave them. [rawCreate] is the transport call that takes arbitrary properties; the typed
 * production create is used wherever it can express the file.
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
        is Outcome.Value -> place(planned.value, withoutSha256 = kind == PoisonKind.UnreadableBase)
      }

  /** Removes every [poisonFiles] entry of the listing, stopping at the first failure. */
  suspend fun delete(quarantined: Map<String, QuarantineReason>): DriveWipe =
      when (val listed = drive.call { list(it) }.outcome()) {
        is Outcome.Failure -> DriveWipe.Failed(listed.code, 0)
        is Outcome.Value -> deleteAll(listed.value.poisonFiles(quarantined))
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
        PoisonKind.UnreadableBase -> encode(emptyEnvelope(now()), SyncFileKind.Base)
      }

  /** Stamped ahead of Google's clock, from a listing, not of this device's. */
  private suspend fun futureStamped(): Outcome<PlantedFile> {
    val serverTime =
        (drive.call { list(it) }.outcome() as? Outcome.Value<Listing>)?.value?.serverTime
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
  ): Outcome<PlantedFile> =
      when (val encoded = codec.encode(envelope)) {
        is SyncEncodeResult.Encoded ->
            Outcome.Value(
                PlantedFile(
                    properties =
                        SyncFileProperties(
                            kind = kind,
                            datasetId = envelope.datasetId,
                            node = envelope.node,
                            formatVersion = formatVersion,
                            sha256 = encoded.digests.sha256,
                            contentHash = PLACEHOLDER_HASH.takeIf { kind == SyncFileKind.Base },
                            manifestSha256 = PLACEHOLDER_HASH.takeIf { kind == SyncFileKind.Base },
                            supersedes = emptyList(),
                        ),
                    bytes = encoded.bytes,
                )
            )
        else -> Outcome.Failure(ENCODE)
      }

  private suspend fun place(file: PlantedFile, withoutSha256: Boolean): PoisonUpload =
      when (val ids = drive.call { generateIds(it, 1) }.outcome()) {
        is Outcome.Failure -> PoisonUpload.Failed(ids.code)
        is Outcome.Value -> {
          val id = ids.value.single()
          val created =
              if (withoutSha256) {
                val properties = file.properties.toDriveProperties() - SHA256_KEY
                drive.call { rawCreate(it, id, properties, file.bytes) }
              } else {
                drive.call { create(it, id, file.properties, file.bytes) }
              }
          created.failureCode()?.let(PoisonUpload::Failed) ?: PoisonUpload.Uploaded
        }
      }

  private class PlantedFile(val properties: SyncFileProperties, val bytes: ByteArray)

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
    const val NO_TIME = "no_server_time"
    const val ENCODE = "encode_failed"
  }
}

private fun Random.hex(bytes: Int): String =
    nextBytes(bytes).joinToString("") { it.toUByte().toString(HEX_RADIX).padStart(2, '0') }

private const val HEX_RADIX = 16
