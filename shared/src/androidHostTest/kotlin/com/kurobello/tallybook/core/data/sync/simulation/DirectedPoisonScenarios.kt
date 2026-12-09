package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncEncodeResult
import com.kurobello.tallybook.core.data.sync.SyncFileFormat
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.debug.PoisonFiles
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.data.sync.debug.PoisonUpload
import com.kurobello.tallybook.core.data.sync.manifestDigest
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.toDriveProperties
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Instant

private val GRANT = DriveAccessGrant("directed-token", GoogleScopes.driveAccess)
private const val POISON_SEED = 4_242L
private const val PLACEHOLDER_HASH =
    "0000000000000000000000000000000000000000000000000000000000000000"

/** The foreign installation that writes every forged file; no device of a world has this node. */
internal const val POISON_NODE = "dead0000beef0000"

/**
 * The production debug tool that plants poison files, over [this] device's own drive access and a
 * seeded random so the node and tag names it invents are the same in every run.
 */
internal fun SimDevice.poisonFiles(): PoisonFiles =
    PoisonFiles(
        drive = inSession<OwnerDrive>(),
        codec = inSession<SyncCodec>(),
        rawCreate = { _, id, properties, bytes -> view.createRaw(id, properties, bytes) },
        now = clock::trueNow,
        random = Random(POISON_SEED + index),
    )

/** Plants [kind] through the debug tool and marks the new file as poison for the invariants. */
internal suspend fun Scene.plant(device: SimDevice, kind: PoisonKind): String {
  val before = drive.audit.size
  assertEquals(PoisonUpload.Uploaded, device.poisonFiles().upload(kind), "the tool planted $kind")
  val id = drive.createdFrom(before).single { it.device == device.index }.id
  invariants.markPoison(id)
  return id
}

/** An etiqueta row stamped at [stamp], the smallest thing a forged file can carry. */
internal fun forgedEtiqueta(id: String, stamp: ChangeStamp): SyncAggregate =
    SyncAggregate.of(
        EtiquetaRow(
            id = id,
            nombre = id,
            descripcion = null,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp.value,
            deletedAt = null,
        )
    )

internal fun forgedStamp(serverTime: Instant, ahead: Duration): ChangeStamp =
    ChangeStamp.of(
        (Instant.fromEpochSeconds(serverTime.epochSeconds) + ahead).toEpochMilliseconds(),
        0,
        POISON_NODE,
    )

/**
 * Uploads an envelope of a foreign installation (node [POISON_NODE]) through the production codec,
 * as a change, or as a base when [base] is given, and marks it as poison. [creator] only says whose
 * connection makes the call.
 */
internal suspend fun Scene.forge(
    creator: SimDevice,
    aggregates: List<SyncAggregate>,
    base: SyncBaseInfo? = null,
): String {
  val envelope =
      SyncEnvelope(
          schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
          datasetId = creator.session.dataset.id,
          ownerSubject = SIM_ACCOUNT.subject,
          node = POISON_NODE,
          createdAt = creator.clock.trueNow(),
          aggregates = aggregates.sortedBy { it.key },
          base = base,
      )
  val encoded = assertIs<SyncEncodeResult.Encoded>(SyncCodec().encode(envelope))
  val properties =
      SyncFileProperties(
          kind = envelope.kind,
          datasetId = envelope.datasetId,
          node = POISON_NODE,
          formatVersion = SyncFileFormat.VERSION,
          sha256 = encoded.digests.sha256,
          contentHash = base?.contentHash,
          manifestSha256 = base?.let { manifestDigest(it.manifest) },
          supersedes = base?.supersedes.orEmpty(),
      )
  val id = idFrom(creator.view.generateIds(GRANT, 1))
  assertIs<GoogleApiResult.Success<*>>(creator.view.create(GRANT, id, properties, encoded.bytes))
  invariants.markPoison(id)
  return id
}

/** A base that holds [aggregates] and claims to contain and supersede nothing but [supersedes]. */
internal fun forgedBaseInfo(
    aggregates: List<SyncAggregate>,
    supersedes: List<String> = emptyList(),
) =
    SyncBaseInfo(
        manifest = emptyList(),
        supersedes = supersedes,
        contentHash = CanonicalContent.hash(aggregates.sortedBy { it.key }.asSequence()),
    )

/**
 * Plants a base with no `sha256`, which every listing reports as an unreadable base, that claims to
 * supersede [supersedes]. It goes through the raw path the debug tool uses.
 */
internal suspend fun Scene.plantUnreadableBase(
    creator: SimDevice,
    supersedes: List<String> = emptyList(),
): String {
  val properties =
      SyncFileProperties(
              kind = SyncFileKind.Base,
              datasetId = creator.session.dataset.id,
              node = POISON_NODE,
              formatVersion = SyncFileFormat.VERSION,
              sha256 = PLACEHOLDER_HASH,
              contentHash = PLACEHOLDER_HASH,
              manifestSha256 = PLACEHOLDER_HASH,
              supersedes = supersedes,
          )
          .toDriveProperties() - "sha256"
  val id = idFrom(creator.view.generateIds(GRANT, 1))
  assertIs<GoogleApiResult.Success<*>>(creator.view.createRaw(id, properties, ByteArray(8)))
  invariants.markPoison(id)
  return id
}

private fun idFrom(result: GoogleApiResult<List<String>>): String =
    (assertIs<GoogleApiResult.Success<List<String>>>(result)).value.single()

/** What a device's database says about a file it set aside. */
internal fun SimDevice.quarantineOf(fileId: String): QuarantineReason? =
    stateStore().quarantined()[fileId]

internal fun SimDevice.pauseCode(): SyncPause? = stateStore().current()?.pause
