package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncMerge
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult

/** Reports a compaction that stopped for [reason]; counts and codes only. */
internal fun CycleContext.reportAborted(reason: SyncReasonCode, step: SyncStep) =
    telemetry.event(SyncReport(SyncEventKey.COMPACTION_ABORTED, reason = reason, step = step))

/** Ends a compaction that has nothing wrong to report to the person: the cycle goes on. */
internal fun CycleContext.abortCompaction(reason: SyncReasonCode): Step.Stop {
  reportAborted(reason, SyncStep.COMPACT)
  return Step.Stop(SyncStatus.UpToDate(clock.now()))
}

/** What folding Drive's files and comparing the result with the local rows came to. */
internal sealed interface Attempt {
  class Verified(val aggregates: List<SyncAggregate>, val hash: String) : Attempt

  data object Mismatch : Attempt

  class Stopped(val status: SyncStatus) : Attempt
}

/**
 * Downloads the files of a [CompactionPlan] and folds them, from Drive's bytes only, into the
 * sorted content of the new base, which must hash like the local rows. A file that is gone ends the
 * compaction quietly (another device compacted); a file that cannot be read pauses it.
 *
 * With several writers, a *dataset file* is a listed file of this dataset whatever installation
 * wrote it, a *foreign file* is a dataset file written by another installation, and an *absorbed
 * file* belongs to a former dataset this database applied. The *manifest* of the new base names
 * every listed dataset file that is not quarantined or declined, foreign ones included, plus the
 * absorbed files. The *fold* is the merge of the downloaded bases and uncovered changes (and the
 * absorbed files), each decoded against the dataset its own listing entry names. It equals the
 * local rows because every listed dataset file is applied or covered by a downloaded base and the
 * outbox is empty, so a foreign row that beat a local one, or lost to it, is in both.
 */
internal class CompactionFold(
    private val drive: OwnerDrive,
    private val codec: SyncCodec,
    private val localStore: SyncLocalStore,
    private val context: CycleContext,
    private val tuning: CompactionTuning = CompactionTuning.Default,
) {
  suspend fun attempt(plan: CompactionPlan, listing: Listing): Attempt =
      when (val folded = fold(plan, listing)) {
        is Step.Stop -> Attempt.Stopped(folded.status)
        is Step.Ok -> compare(folded.value)
      }

  /** The fold and the local rows agree only if nothing was applied outside the downloaded files. */
  private suspend fun compare(aggregates: List<SyncAggregate>): Attempt {
    val local =
        when (val outcome = localStore.localHash()) {
          is DataOutcome.Failure ->
              return Attempt.Stopped(SyncStatus.Failed("local_storage", retryable = true))
          is DataOutcome.Success -> outcome.data
        }
    val hash = CanonicalContent.hash(aggregates.asSequence())
    return when {
      local.outboxSize > 0 ->
          Attempt.Stopped(context.abortCompaction(SyncReasonCode.OUTBOX_CHANGED).status)
      hash == local.hash && !tuning.forceHashMismatch -> Attempt.Verified(aggregates, hash)
      else -> Attempt.Mismatch
    }
  }

  private suspend fun fold(plan: CompactionPlan, listing: Listing): Step<List<SyncAggregate>> {
    val listed = listing.files.filterIsInstance<SyncFile.Recognized>().associateBy { it.fileId }
    var folded: Map<AggregateKey, SyncAggregate> = emptyMap()
    for (id in plan.download) {
      val step = listed[id]?.let { envelope(it) } ?: context.abortCompaction(DOWNLOAD_MISSING)
      if (step is Step.Stop) return step
      folded = SyncMerge.merge(folded, (step as Step.Ok).value.aggregates.asSequence()).aggregates
    }
    return Step.Ok(folded.values.sortedBy { it.key })
  }

  private suspend fun envelope(file: SyncFile.Recognized): Step<SyncEnvelope> {
    val call = drive.call { download(it, file.fileId, SyncCodec.DEFAULT_MAX_BYTES) }
    if (call.isMissing()) return context.abortCompaction(DOWNLOAD_MISSING)
    return context.settle(call).andThen { bytes ->
      val expected = SyncExpectation(drive.owner.subject, file.datasetId, file.sha256)
      when (val decoded = codec.decode(bytes, expected)) {
        is SyncDecodeResult.Failed -> unreadable(file, decoded.error)
        is SyncDecodeResult.Decoded ->
            if (decoded.envelope.kind == file.kind) {
              Step.Ok(decoded.envelope)
            } else {
              unreadable(file, SyncDecodeError.Malformed)
            }
      }
    }
  }

  private fun DriveCall<ByteArray>.isMissing(): Boolean =
      this is DriveCall.Completed &&
          result.let { it is GoogleApiResult.Failure && it.error == GoogleApiError.NotFound }

  /**
   * A change that cannot be read is quarantined, so it is never in a manifest or deleted; a base
   * that cannot be read is not, because the dataset then needs the person's choice, not a skip. A
   * file that only needs a newer app is neither.
   */
  private suspend fun unreadable(file: SyncFile.Recognized, error: SyncDecodeError): Step.Stop {
    if (error == SyncDecodeError.UpdateRequired) {
      context.pause(SyncPause.UpdateRequired)
      return Step.Stop(SyncStatus.UpdateRequired)
    }
    val digest = error == SyncDecodeError.DigestMismatch
    if (file.kind == SyncFileKind.Change) {
      context.stateStore.quarantine(
          file.fileId,
          if (digest) QuarantineReason.DigestMismatch else QuarantineReason.DecodeFailed,
      )
    }
    context.pause(SyncPause.CouldNotVerify, error.code)
    context.reportAborted(
        if (digest) SyncReasonCode.DIGEST_MISMATCH else SyncReasonCode.DECODE_FAILED,
        SyncStep.COMPACT,
    )
    return Step.Stop(SyncStatus.CouldNotVerify)
  }

  private companion object {
    val DOWNLOAD_MISSING = SyncReasonCode.DOWNLOAD_MISSING
  }
}
