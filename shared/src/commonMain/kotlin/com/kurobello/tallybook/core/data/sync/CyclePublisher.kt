package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val UPLOAD_MISMATCH = "upload_mismatch"
internal const val UPLOAD_MISSING = "upload_missing"

/** What a capture turned into: nothing to publish, a file ready to stage, or why it cannot be. */
internal sealed interface Prepared {
  data object NothingToPublish : Prepared

  data object LocalFailure : Prepared

  data class TooLarge(val bytes: Long) : Prepared

  data class NotRestorable(val reason: SyncDecodeError) : Prepared

  class Ready(
      val properties: SyncFileProperties,
      val bytes: ByteArray,
      val digests: Digests,
      val keys: Map<AggregateKey, ChangeStamp>,
      val plan: StagedPlan?,
  ) : Prepared {
    /** A base that supersedes others is a compaction's; the first base supersedes nothing. */
    val compaction: Boolean
      get() = plan?.supersedes?.isNotEmpty() == true
  }
}

private fun Prepared.carriesStampAbove(limitMillis: Long): Boolean =
    this is Prepared.Ready && keys.values.any { it.epochMillis > limitMillis }

/**
 * Turns the dataset's unpublished rows into the file to upload: the first base when the dataset has
 * none and no file is left to apply, otherwise a change file of every outbox key. Local work only;
 * it never touches Drive.
 */
internal class PublicationPreparer(
    private val owner: Dataset.Google,
    private val localStore: SyncLocalStore,
    private val stateStore: SyncStateStore,
    private val codec: SyncCodec,
    private val node: suspend () -> DataOutcome<String>,
    private val clock: Clock,
) {
  suspend fun prepare(decision: ListingDecision): Prepared {
    val installation = (node() as? DataOutcome.Success)?.data ?: return Prepared.LocalFailure
    return when (decision) {
      is ListingDecision.NeedsFirstBase ->
          // Its content would lack the unapplied files while another device could mark them
          // covered by a base that is later compacted.
          if (decision.toApply.isEmpty()) {
            firstBase(decision.manifest, installation)
          } else {
            Prepared.NothingToPublish
          }
      is ListingDecision.Ready -> changes(installation)
      // Every other decision ends the cycle before anything is captured.
      else -> Prepared.NothingToPublish
    }
  }

  private suspend fun firstBase(manifest: List<String>, installation: String): Prepared =
      when (val captured = localStore.captureBase()) {
        is DataOutcome.Failure -> Prepared.LocalFailure
        is DataOutcome.Success -> {
          val aggregates = captured.data.aggregates.sortedBy { it.key }
          val files = manifest.sorted()
          val kinds = stateStore.readTransaction { appliedFiles() }
          val info =
              SyncBaseInfo(
                  manifest = files,
                  supersedes = emptyList(),
                  contentHash = CanonicalContent.hash(aggregates.asSequence()),
              )
          val plan =
              StagedPlan(
                  manifest = files.mapNotNull { id -> kinds[id]?.let { id to it } }.toMap(),
                  supersedes = emptySet(),
                  cleanup = emptySet(),
              )
          encode(aggregates, info, captured.data.outboxKeys, plan, installation)
        }
      }

  private suspend fun changes(installation: String): Prepared =
      if (stateStore.readTransaction { outboxSize() } == 0) {
        Prepared.NothingToPublish
      } else {
        when (val captured = localStore.captureChanges()) {
          is DataOutcome.Failure -> Prepared.LocalFailure
          is DataOutcome.Success ->
              captured.data?.let { content ->
                val aggregates = content.aggregates.sortedBy { it.key }
                encode(aggregates, null, content.outboxKeys, null, installation)
              } ?: Prepared.NothingToPublish
        }
      }

  /** A base folded from Drive's own files: it captures no outbox key, so none leaves the outbox. */
  suspend fun compactedBase(
      aggregates: List<SyncAggregate>,
      info: SyncBaseInfo,
      plan: StagedPlan,
  ): Prepared {
    val installation = (node() as? DataOutcome.Success)?.data ?: return Prepared.LocalFailure
    return encode(aggregates, info, emptyMap(), plan, installation)
  }

  private fun encode(
      aggregates: List<SyncAggregate>,
      base: SyncBaseInfo?,
      keys: Map<AggregateKey, ChangeStamp>,
      plan: StagedPlan?,
      installation: String,
  ): Prepared {
    val envelope =
        SyncEnvelope(
            schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
            datasetId = owner.id,
            ownerSubject = owner.subject,
            node = installation,
            createdAt = clock.now(),
            aggregates = aggregates,
            base = base,
        )
    return when (val encoded = codec.encode(envelope)) {
      is SyncEncodeResult.TooLarge -> Prepared.TooLarge(encoded.bytes)
      is SyncEncodeResult.NotRestorable -> Prepared.NotRestorable(encoded.reason)
      is SyncEncodeResult.Encoded ->
          Prepared.Ready(
              properties =
                  SyncFileProperties(
                      kind = envelope.kind,
                      datasetId = owner.id,
                      node = installation,
                      formatVersion = SyncFileFormat.VERSION,
                      sha256 = encoded.digests.sha256,
                      contentHash = base?.contentHash,
                      manifestSha256 = base?.let { manifestDigest(it.manifest) },
                      supersedes = base?.supersedes.orEmpty(),
                  ),
              bytes = encoded.bytes,
              digests = encoded.digests,
              keys = keys,
              plan = plan,
          )
    }
  }
}

/** SHA-256 of the manifest's file IDs, sorted and newline-separated. */
internal fun manifestDigest(manifest: List<String>): String =
    sha256Digest()
        .also { it.update(manifest.sorted().joinToString("\n").encodeToByteArray()) }
        .hex()

/** What an acknowledged upload leaves: its stored [size] and the listing taken right after it. */
internal class Uploaded(val size: Long, val listing: Listing)

/**
 * One listing after an upload is acknowledged: an erase that landed between this cycle's first
 * listing and its create names the dataset now. The file just written [id] is then a stray, deleted
 * by ID in case a lagging listing does not show it yet. A failed listing ends the cycle with its
 * status; the upload stays acknowledged and the next cycle checks again.
 */
private suspend fun CycleContext.checkErased(drive: OwnerDrive, id: String): Step<Listing> {
  val listed = listing(drive)
  if ((listed as? Step.Stop)?.status == SyncStatus.ErasedElsewhere) {
    drive.call { delete(it, id) }
  }
  return listed
}

/**
 * Stages, uploads, verifies and acknowledges what a [PublicationPreparer] produced. Staging comes
 * first so a kill at any later point leaves an ID the next cycle can settle by asking Drive.
 */
internal class CyclePublisher(
    private val drive: OwnerDrive,
    private val preparer: PublicationPreparer,
    private val verifier: UploadVerifier,
    private val context: CycleContext,
) {
  /**
   * The upload acknowledged, `null` when nothing was published.
   *
   * A stamp above [serverTime] plus the tolerance never leaves the device. The repair at the start
   * of the cycle restamps such rows, but a write that drew its stamp before the repair's clock
   * reset can commit after it; the cycle then ends as [SyncStatus.Pending] before anything is
   * staged and the next repair restamps the row, which is still unpublished.
   */
  suspend fun publish(decision: ListingDecision, serverTime: Instant?): Step<Uploaded?> {
    context.step = SyncStep.CAPTURE
    val prepared = preparer.prepare(decision)
    return if (
        serverTime != null && prepared.carriesStampAbove(ClockGuard.limitMillis(serverTime))
    ) {
      Step.Stop(SyncStatus.Pending)
    } else {
      publishPrepared(prepared)
    }
  }

  /** Uploads a file that is already prepared: the compaction's base takes the same path. */
  suspend fun publishPrepared(prepared: Prepared): Step<Uploaded?> =
      when (prepared) {
        Prepared.NothingToPublish -> Step.Ok(null)
        Prepared.LocalFailure -> Step.Stop(SyncStatus.Failed("local_storage", retryable = true))
        is Prepared.TooLarge -> {
          context.step = SyncStep.ENCODE
          context.pause(SyncPause.TooLarge)
          Step.Stop(SyncStatus.TooLarge)
        }
        is Prepared.NotRestorable -> {
          context.step = SyncStep.ENCODE
          context.telemetry.event(
              SyncReport(
                  SyncEventKey.UPLOAD_VERIFY_FAILED,
                  reason = SyncReasonCode.NOT_RESTORABLE,
                  step = SyncStep.ENCODE,
              )
          )
          Step.Stop(SyncStatus.Failed("not_restorable:${prepared.reason.code}", retryable = false))
        }
        is Prepared.Ready -> upload(prepared)
      }

  private suspend fun upload(prepared: Prepared.Ready): Step<Uploaded> {
    context.step = SyncStep.UPLOAD
    return generateId().andThen { id ->
      stage(id, prepared)
      recheck()
          .andThen { create(id, prepared) }
          .andThen { created ->
            context.checkpoints.reached(SyncCheckpoint.AfterCreate)
            context.step = SyncStep.VERIFY
            verify(id, prepared, created)
          }
          .andThen { size -> context.checkErased(drive, id).map { Uploaded(size, it) } }
    }
  }

  private suspend fun generateId(): Step<String> =
      when (val ids = context.settle(drive.call { generateIds(it, 1) })) {
        is Step.Stop -> ids
        is Step.Ok -> Step.Ok(ids.value.single())
      }

  private suspend fun stage(id: String, prepared: Prepared.Ready) {
    val file = StagedFile(id, prepared.properties.kind, prepared.digests)
    context.stateStore.stage(file, prepared.keys, prepared.plan)
    if (prepared.compaction) context.stateStore.setCompactionPhase(CompactionPhase.Uploading)
    context.checkpoints.reached(SyncCheckpoint.AfterStage)
  }

  /** Nothing is created for a session that closed or an account that changed since the stage. */
  private suspend fun recheck(): Step<Unit> {
    currentCoroutineContext().ensureActive()
    if (!context.sessionIsCurrent()) return Step.Stop(SyncStatus.Pending)
    return when (val grant = drive.grant()) {
      is GoogleAccessResult.Failure -> Step.Stop(grant.error.toStatus())
      is GoogleAccessResult.Success -> Proceed
    }
  }

  /** `null` after a `Conflict`: the ID exists, so verification reads it back instead. */
  private suspend fun create(id: String, prepared: Prepared.Ready): Step<SyncFile.Recognized?> {
    val call = drive.call { create(it, id, prepared.properties, prepared.bytes) }
    val conflict =
        call is DriveCall.Completed &&
            call.result.let { it is GoogleApiResult.Failure && it.error == GoogleApiError.Conflict }
    return if (conflict) Step.Ok(null) else context.settle(call)
  }

  private suspend fun verify(
      id: String,
      prepared: Prepared.Ready,
      created: SyncFile.Recognized?,
  ): Step<Long> {
    val granted =
        drive.withFreshGrant(
            isUnauthorized = { it is VerifyResult.Failed && it.error.isUnauthorized() }
        ) { grant ->
          verifier.verify(grant, created, id, prepared.digests)
        }
    return when (granted) {
      is Granted.NoToken -> Step.Stop(granted.error.toStatus())
      is Granted.Value ->
          when (val result = granted.value) {
            VerifyResult.Match -> acknowledge(prepared)
            VerifyResult.Mismatch -> discard(UPLOAD_MISMATCH)
            VerifyResult.Missing -> discard(UPLOAD_MISSING)
            is VerifyResult.Failed -> Step.Stop(context.stopFor(result.error))
          }
    }
  }

  private suspend fun acknowledge(prepared: Prepared.Ready): Step<Long> {
    verifier.acknowledge()
    return Step.Ok(prepared.digests.size)
  }

  /** Lets the verifier's own reconcile delete the bad file and clear the stage. */
  private suspend fun discard(reason: String): Step<Nothing> {
    drive.withFreshGrant(
        isUnauthorized = { it is ReconcileResult.Pending && it.error.isUnauthorized() }
    ) {
      verifier.reconcileStaged(it)
    }
    return Step.Stop(SyncStatus.Failed(reason, retryable = true))
  }
}
