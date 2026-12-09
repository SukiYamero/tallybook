package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.ChoiceReason
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import kotlin.time.Instant

private const val MIB = 1024L * 1024
private const val MAX_BATCH_BYTES = 12 * MIB

/**
 * The decoded objects of a batch stay in memory until it commits, and a file inflates to many times
 * its stored size, so the stored cap alone lets a batch of well-compressed files hold a hundred
 * MiB. 16 MiB of inflated text is a few tens of MiB of objects: room for hundreds of ordinary
 * changes, small against the memory of a phone, and one file alone is still at most the codec's 64
 * MiB inflated cap.
 */
private const val MAX_BATCH_DECODED_BYTES = 16 * MIB

/** How one [SyncApplier.apply] ended. Nothing here carries a file ID or row content. */
internal sealed interface ApplyResult {
  /**
   * Every file that could be applied is committed. [files] counts the files downloaded and
   * committed (covered files are not counted), [repaired] the rows the repairs wrote and
   * [quarantined] the files this step set aside.
   */
  data class Applied(val files: Int, val repaired: Int, val quarantined: Int) : ApplyResult

  data object NothingToApply : ApplyResult

  /** A file vanished from Drive: the listing is stale, nothing of its batch was written. */
  data object Relist : ApplyResult

  data class Paused(val pause: SyncPause, val detail: String?) : ApplyResult

  /** A token or Drive error, untouched: the caller maps it with its own context. */
  class DriveFailure(val call: DriveCall<*>) : ApplyResult

  /** A storage failure, already reported. */
  data object LocalFailure : ApplyResult
}

private val reasonCodes =
    mapOf(
        QuarantineReason.DigestMismatch to SyncReasonCode.DIGEST_MISMATCH,
        QuarantineReason.DecodeFailed to SyncReasonCode.DECODE_FAILED,
        QuarantineReason.UnreadableProperties to SyncReasonCode.DECODE_FAILED,
        QuarantineReason.FutureStamp to SyncReasonCode.FUTURE_STAMP,
        QuarantineReason.WrongOwner to SyncReasonCode.WRONG_OWNER,
        QuarantineReason.TooLarge to SyncReasonCode.TOO_LARGE,
    )

private val SyncFile.Recognized.isOversized: Boolean
  get() = (size ?: 0) > SyncCodec.DEFAULT_MAX_BYTES

/**
 * One apply step over the files the listing analysis chose ([toApply], current bases first and then
 * changes, none of them quarantined): it screens, downloads, quarantines what cannot be read and
 * commits the rest in batches, with the repairs once at the end. A batch holds at most
 * [MAX_BATCH_BYTES] stored bytes and stops growing once its files inflate to
 * [MAX_BATCH_DECODED_BYTES]. It knows nothing about cycles, pauses or statuses, so the sync cycle
 * and the private join and convergence build their own.
 *
 * It does not release future-stamp quarantines: the listing step does, because a lone quarantined
 * file leaves nothing to apply.
 *
 * Limits: a kill between batches leaves the rest to the next apply, whose last batch repairs; a
 * pause or a re-list in the middle of a step leaves the repairs to the next apply that commits; and
 * a remainder that is only a listing ghost leaves the repair for the next file that arrives (the
 * README's incomplete-view limit). Repairs also run when the last batch has files that wrote
 * nothing: they are idempotent, and whether the merge wrote is only known inside its transaction.
 *
 * Files whose listed size is above the codec cap are never downloaded: the download would only fail
 * with `InvalidResponse` on every cycle. They are quarantined as [QuarantineReason.TooLarge] and,
 * like every quarantined file, never deleted.
 */
// Each parameter is a distinct collaborator that the cycle, the join and the convergence share;
// bundling them would only rename the same list.
@Suppress("LongParameterList")
internal class SyncApplier(
    private val fetcher: SyncFileFetcher,
    private val localStore: SyncLocalStore,
    private val stateStore: SyncStateStore,
    private val clock: ChangeClock,
    private val checkpoints: SyncCheckpoints,
    private val telemetry: SyncTelemetry,
    private val failures: DataFailureReporter,
    private val repairs: (TallybookDatabase, ChangeClock) -> Int,
    private val batchBytes: Long = MAX_BATCH_BYTES,
    private val batchDecodedBytes: Long = MAX_BATCH_DECODED_BYTES,
) {

  /**
   * [listedKinds] are the kinds of listed files outside [toApply] (a protection base that a
   * received manifest covers); a covered ID that is in neither is recorded as a change.
   */
  suspend fun apply(
      toApply: List<SyncFile.Recognized>,
      serverTime: Instant,
      listedKinds: Map<String, SyncFileKind> = emptyMap(),
  ): ApplyResult {
    if (toApply.isEmpty()) return ApplyResult.NothingToApply
    telemetry.breadcrumb(SyncBreadcrumb.Apply(toApply.size))
    val run = Run(toApply, serverTime, listedKinds)
    return run.execute().also {
      if (it is ApplyResult.Applied) {
        telemetry.breadcrumb(SyncBreadcrumb.ApplyDone(it.files, it.repaired))
      }
    }
  }

  private sealed interface Read {
    class Files(val ok: List<FetchResult.Ok>, val unreadable: List<FetchResult.Unreadable>) : Read

    class Stop(val result: ApplyResult) : Read
  }

  // The phases of one step share its counters; splitting them would pass the same fields around.
  @Suppress("TooManyFunctions")
  private inner class Run(
      val input: List<SyncFile.Recognized>,
      val serverTime: Instant,
      listed: Map<String, SyncFileKind>,
  ) {
    val bound = StampBound.limit(serverTime)
    val listedKinds = listed + input.associate { it.fileId to it.kind }
    val covered = mutableSetOf<String>()
    var applied = 0
    var repaired = 0
    var quarantined = 0
    var wrote = false
    var fetchReached = false

    /** The files of the last read that the decoded budget left for a later batch. */
    var deferred = emptyList<SyncFile.Recognized>()

    suspend fun execute(): ApplyResult {
      val (oversized, readable) = input.partition { it.isOversized }
      val bases = readable.filter { it.kind == SyncFileKind.Base }
      val changes = readable.filter { it.kind == SyncFileKind.Change }
      return screened(oversized)
          ?: applyBases(bases, changes)
          ?: applyChanges(changes)
          ?: ApplyResult.Applied(applied, repaired, quarantined)
    }

    suspend fun applyBases(
        bases: List<SyncFile.Recognized>,
        changes: List<SyncFile.Recognized>,
    ): ApplyResult? {
      for ((index, base) in bases.withIndex()) {
        val stop =
            runBatch(listOf(base)) { manifest ->
              index == bases.lastIndex &&
                  changes.all { it.fileId in covered || it.fileId in manifest }
            }
        if (stop != null) return stop
      }
      return null
    }

    suspend fun applyChanges(changes: List<SyncFile.Recognized>): ApplyResult? {
      var waiting = changes.filter { it.fileId !in covered }
      while (waiting.isNotEmpty()) {
        val batch = waiting.firstBatch()
        val later = waiting.drop(batch.size)
        val stop = runBatch(batch) { later.isEmpty() && deferred.isEmpty() }
        if (stop != null) return stop
        waiting = deferred + later
      }
      return null
    }

    /** Sets oversized files aside; an oversized base also pauses, like any unreadable base. */
    suspend fun screened(oversized: List<SyncFile.Recognized>): ApplyResult? {
      oversized.forEach { setAside(it, QuarantineReason.TooLarge, null) }
      return if (oversized.any { it.kind == SyncFileKind.Base }) {
        ApplyResult.Paused(SyncPause.ChoiceRequired, ChoiceReason.UnreadableBase.name)
      } else {
        null
      }
    }

    /**
     * Fetches, quarantines and commits one batch; `null` means go on. [isLast] receives the IDs the
     * batch's bases cover and says whether no batch can follow, which is when the repairs run.
     */
    suspend fun runBatch(
        files: List<SyncFile.Recognized>,
        isLast: (manifest: Set<String>) -> Boolean,
    ): ApplyResult? =
        when (val read = read(files)) {
          is Read.Stop -> read.result
          is Read.Files -> commitRead(read, isLast)
        }

    suspend fun commitRead(read: Read.Files, isLast: (Set<String>) -> Boolean): ApplyResult? {
      val coveredNow =
          read.ok
              .mapNotNull { it.envelope.base }
              .flatMap { it.manifest }
              .associateWith { listedKinds[it] ?: SyncFileKind.Change }
      if (!fetchReached) {
        fetchReached = true
        checkpoints.reached(SyncCheckpoint.AfterApplyFetch)
      }
      read.unreadable.forEach { setAside(it.file, it.reason, it.maxStampMillis) }
      val last = isLast(coveredNow.keys)
      return if (read.ok.isEmpty()) repairOnly(last) else commit(read.ok, coveredNow, last)
    }

    /** The last batch had nothing to merge: the repairs still run if an earlier batch wrote. */
    suspend fun repairOnly(last: Boolean): ApplyResult? {
      if (!last || !wrote) return null
      return when (val outcome = localStore.runRepairs(clock, repairs)) {
        is DataOutcome.Failure -> localFailure(outcome.error)
        is DataOutcome.Success -> {
          repaired += outcome.data
          checkpoints.reached(SyncCheckpoint.AfterApply)
          null
        }
      }
    }

    /** `null` when committed, the result to return otherwise. */
    suspend fun commit(
        ok: List<FetchResult.Ok>,
        coveredNow: Map<String, SyncFileKind>,
        last: Boolean,
    ): ApplyResult? {
      val batch =
          ApplyBatch(
              files = ok.map { ReceivedFile(it.file.fileId, it.file.kind, it.envelope) },
              covered = coveredNow,
              bound = bound,
          )
      return when (val outcome = localStore.apply(batch, clock, repairs.takeIf { last })) {
        is DataOutcome.Failure -> localFailure(outcome.error)
        is DataOutcome.Success -> {
          applied += ok.size
          repaired += outcome.data.repaired
          wrote = wrote || outcome.data.written > 0
          covered += coveredNow.keys
          checkpoints.reached(SyncCheckpoint.AfterApply)
          null
        }
      }
    }

    suspend fun read(files: List<SyncFile.Recognized>): Read {
      deferred = emptyList()
      return when (val outcome = fetcher.fetch(files, serverTime, batchDecodedBytes)) {
        is FetchOutcome.DriveFailure -> Read.Stop(ApplyResult.DriveFailure(outcome.call))
        is FetchOutcome.UpdateRequired -> {
          telemetry.event(SyncReport(SyncEventKey.NEWER_FORMAT, step = SyncStep.APPLY))
          Read.Stop(ApplyResult.Paused(SyncPause.UpdateRequired, null))
        }
        is FetchOutcome.Fetched -> {
          deferred = outcome.deferred
          classify(outcome.results)
        }
      }
    }

    suspend fun classify(results: List<FetchResult>): Read {
      if (results.any { it is FetchResult.Missing }) return Read.Stop(ApplyResult.Relist)
      val unreadable = results.filterIsInstance<FetchResult.Unreadable>()
      val blocking = unreadable.firstOrNull {
        it.file.kind == SyncFileKind.Base && it.reason != QuarantineReason.FutureStamp
      }
      return if (blocking != null) {
        pauseForBase(blocking)
      } else {
        Read.Files(results.filterIsInstance<FetchResult.Ok>(), unreadable)
      }
    }

    suspend fun pauseForBase(base: FetchResult.Unreadable): Read.Stop {
      setAside(base.file, base.reason, base.maxStampMillis)
      val detail =
          if (base.reason == QuarantineReason.WrongOwner) {
            ChoiceReason.OtherOwner
          } else {
            ChoiceReason.UnreadableBase
          }
      return Read.Stop(ApplyResult.Paused(SyncPause.ChoiceRequired, detail.name))
    }

    suspend fun setAside(file: SyncFile.Recognized, reason: QuarantineReason, maxStamp: Long?) {
      stateStore.quarantine(file.fileId, reason, maxStamp)
      quarantined++
      telemetry.event(
          SyncReport(
              SyncEventKey.FILE_UNREADABLE,
              reason = reasonCodes[reason] ?: SyncReasonCode.UNKNOWN,
              step = SyncStep.APPLY,
              counts = mapOf(SyncCountKey.QUARANTINED to 1),
          )
      )
    }

    fun localFailure(error: DataError): ApplyResult {
      if (error.cause is ReceiveBoundViolation) {
        telemetry.event(
            SyncReport(
                SyncEventKey.MERGE_INVARIANT,
                reason = SyncReasonCode.FUTURE_STAMP,
                step = SyncStep.APPLY,
            )
        )
      } else {
        failures.onFailure(DataOperation.SYNC_APPLY, error.cause ?: error)
      }
      return ApplyResult.LocalFailure
    }

    /**
     * The leading files that fit [batchBytes] stored bytes, one at least; unsized counts as the
     * cap.
     */
    fun List<SyncFile.Recognized>.firstBatch(): List<SyncFile.Recognized> {
      var bytes = 0L
      var count = 0
      for (file in this) {
        bytes += file.size ?: SyncCodec.DEFAULT_MAX_BYTES
        if (count > 0 && bytes > batchBytes) break
        count++
      }
      return take(count)
    }
  }
}
