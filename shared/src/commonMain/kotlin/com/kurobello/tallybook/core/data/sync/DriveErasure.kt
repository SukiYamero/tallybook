package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/** Why an erasure of the owner's Drive files stopped before the listing was proven empty. */
internal enum class DriveErasureReason {
  Offline,
  ConsentRequired,
  PermissionDenied,
  RateLimited,
  StillListed,
  Unknown,
}

/**
 * How an erasure ended. [deleted] counts the Tallybook data files it removed; the temporary files
 * of the Drive access check are counted apart in [accessChecks] so they never read as the person's
 * data. [Incomplete.remaining] is how many files were known to be left: the ones a failed delete
 * pass did not reach, or the last verification's finds; `0` when a failed call left it unknown.
 */
internal sealed interface DriveErasureResult {
  data class Erased(val deleted: Int, val accessChecks: Int = 0) : DriveErasureResult

  data class Incomplete(
      val reason: DriveErasureReason,
      val deleted: Int,
      val remaining: Int,
      val accessChecks: Int = 0,
  ) : DriveErasureResult
}

private const val MAX_ROUNDS = 3
private val DEFAULT_VERIFICATION_GAP = 5.seconds

private val reasonByFailureCode =
    mapOf(
        "permission_denied" to DriveErasureReason.PermissionDenied,
        "rate_limited" to DriveErasureReason.RateLimited,
    )

private val reportReasons =
    mapOf(
        DriveErasureReason.StillListed to SyncReasonCode.STILL_LISTED,
        DriveErasureReason.PermissionDenied to SyncReasonCode.PERMISSION_DENIED,
    )

private fun SyncStatus.toErasureReason(): DriveErasureReason =
    when (this) {
      SyncStatus.Offline -> DriveErasureReason.Offline
      SyncStatus.ConsentRequired -> DriveErasureReason.ConsentRequired
      is SyncStatus.Failed -> reasonByFailureCode[reason] ?: DriveErasureReason.Unknown
      else -> DriveErasureReason.Unknown
    }

private fun SyncFile.isAccessCheck(): Boolean =
    this is SyncFile.Unrecognized && kindValue == ACCESS_CHECK_KIND

/**
 * Bases first (current ones, then those a listed base supersedes), then changes, then everything
 * else: an erasure interrupted halfway leaves other devices a dataset without a base, which they
 * read as "backups missing", never a healthy-looking one.
 */
private fun List<SyncFile>.inErasureOrder(): List<SyncFile> {
  val bases = filterIsInstance<SyncFile.Recognized>().filter { it.kind == SyncFileKind.Base }
  val superseded = bases.flatMapTo(HashSet()) { it.supersedes }
  val (protection, current) = bases.partition { it.fileId in superseded }
  val changes = filterIsInstance<SyncFile.Recognized>().filter { it.kind == SyncFileKind.Change }
  val ranked = current + protection + changes
  val rankedIds = ranked.mapTo(HashSet()) { it.fileId }
  return ranked + filter { it.fileId !in rankedIds }
}

private sealed interface Pass<out T> {
  data class Got<out T>(val value: T) : Pass<T>

  data class Halted(val result: DriveErasureResult.Incomplete) : Pass<Nothing>
}

private inline fun <T, R> Pass<T>.andThen(next: (T) -> Pass<R>): Pass<R> =
    when (this) {
      is Pass.Got -> next(value)
      is Pass.Halted -> this
    }

private const val FIRST_DELETE_STEP = 3
private const val CLEAN_STEP = 4

/** What one erasure has done so far, and where it reports it. */
private class ErasureLedger(private val telemetry: SyncTelemetry) {
  var listedData = 0
  private var deleted = 0
  private var accessChecks = 0
  private var step = SyncStep.ERASE_LIST

  fun enter(next: SyncStep) {
    step = next
    telemetry.breadcrumb(SyncBreadcrumb.Erase(next))
  }

  fun count(file: SyncFile) {
    if (file.isAccessCheck()) accessChecks++ else deleted++
  }

  fun erased() = DriveErasureResult.Erased(deleted, accessChecks)

  fun incomplete(reason: DriveErasureReason, remaining: Int) =
      DriveErasureResult.Incomplete(reason, deleted, remaining, accessChecks)

  fun stillListed(remaining: Int): Pass<Nothing> {
    step = SyncStep.ERASE_VERIFY
    return Pass.Halted(incomplete(DriveErasureReason.StillListed, remaining))
  }

  fun <T, R> settle(call: DriveCall<T>, transform: (T) -> R): Pass<R> =
      when (call) {
        is DriveCall.NoToken -> halted(call.error.toStatus(), remaining = 0)
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Success -> Pass.Got(transform(result.value))
              is GoogleApiResult.Failure -> halted(result.error.toStatus(), remaining = 0)
            }
      }

  fun halted(status: SyncStatus, remaining: Int): Pass<Nothing> =
      Pass.Halted(incomplete(status.toErasureReason(), remaining))

  fun report(result: DriveErasureResult.Incomplete) {
    telemetry.event(
        SyncReport(
            key = SyncEventKey.ERASE_INCOMPLETE,
            reason = reportReasons[result.reason] ?: SyncReasonCode.UNKNOWN,
            step = step,
            counts =
                mapOf(
                    SyncCountKey.FILES to listedData,
                    SyncCountKey.DELETED to result.deleted,
                    SyncCountKey.PENDING to result.remaining,
                ),
        )
    )
  }
}

/**
 * Deletes every Tallybook file of the owner's `appDataFolder`, across every dataset and node, and
 * proves the listing holds none: the Drive half of a Google erasure. Files without a
 * `tallybookKind` are never listed by the remote, so they are never touched and never count against
 * "empty". Nothing is ever created, and a repeated run finishes an interrupted one.
 *
 * Drive's listing can lag behind a delete, so a listed file counts as left only if a lookup by ID
 * still finds it, and a clean result is confirmed by a second pass after [verificationGap].
 *
 * Limit: there is no distributed lock. A device that uploads in the instant after the second empty
 * listing can leave one file behind; that device's next cycle finds no base and pauses as "backups
 * missing", and repeating the erasure removes the stray.
 *
 * [wait] is injectable so tests need no real time.
 */
internal class DriveErasure(
    private val drive: OwnerDrive,
    private val telemetry: SyncTelemetry = SyncTelemetry.None,
    private val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
    private val verificationGap: Duration = DEFAULT_VERIFICATION_GAP,
    private val wait: suspend (Duration) -> Unit = { delay(it) },
) {
  /**
   * [extraIds] are files this device may have created that no listing shows yet: they are deleted
   * by ID, and probed by ID before and after the verification gap. [progress] receives the share of
   * the first deletion pass that is done.
   */
  suspend fun erase(extraIds: Set<String>, progress: (Float) -> Unit = {}): DriveErasureResult =
      Run(extraIds, progress).execute()

  private inner class Run(
      private val extraIds: Set<String>,
      private val progress: (Float) -> Unit,
  ) {
    private val ledger = ErasureLedger(telemetry)
    private var firstDeleteReached = false

    suspend fun execute(): DriveErasureResult {
      ledger.enter(SyncStep.ERASE_LIST)
      val outcome =
          list()
              .andThen { listing ->
                ledger.listedData = listing.count { !it.isAccessCheck() }
                ledger.enter(SyncStep.ERASE_DELETE)
                val unlisted = extraIds - listing.mapTo(HashSet()) { it.fileId }
                deleteInOrder(listing, unlisted, reportProgress = true)
              }
              .andThen { verify() }
      return when (outcome) {
        is Pass.Got -> outcome.value
        is Pass.Halted -> outcome.result.also(ledger::report)
      }
    }

    private suspend fun verify(): Pass<DriveErasureResult.Erased> {
      var lastFound = 0
      var rounds = 0
      var outcome: Pass<DriveErasureResult.Erased>? = null
      while (outcome == null && rounds++ < MAX_ROUNDS) {
        ledger.enter(SyncStep.ERASE_VERIFY)
        outcome =
            when (val round = verifyRound()) {
              is Pass.Halted -> round
              is Pass.Got ->
                  if (round.value == 0) {
                    checkpoints.reached(SyncCheckpoint.ErasureStep(CLEAN_STEP))
                    progress(1f)
                    Pass.Got(ledger.erased())
                  } else {
                    lastFound = round.value
                    null
                  }
            }
      }
      return outcome ?: ledger.stillListed(lastFound)
    }

    /** How many files the round found and deleted; `0` means a confirmed empty listing. */
    private suspend fun verifyRound(): Pass<Int> =
        settleRound().andThen { found ->
          if (found.isEmpty()) {
            Pass.Got(0)
          } else {
            ledger.enter(SyncStep.ERASE_DELETE)
            deleteInOrder(found, emptySet(), reportProgress = false).andThen {
              Pass.Got(found.size)
            }
          }
        }

    /** Empty only when two checks [verificationGap] apart each find nothing. */
    private suspend fun settleRound(): Pass<List<SyncFile>> =
        findExisting().andThen { first ->
          if (first.isNotEmpty()) {
            Pass.Got(first)
          } else {
            wait(verificationGap)
            findExisting()
          }
        }

    private suspend fun findExisting(): Pass<List<SyncFile>> =
        list().andThen { listed ->
          val unlisted = extraIds - listed.mapTo(HashSet()) { it.fileId }
          probe(listed.map { it.fileId } + unlisted)
        }

    private suspend fun probe(ids: List<String>): Pass<List<SyncFile>> {
      val existing = mutableListOf<SyncFile>()
      for (id in ids) {
        when (val found = lookup(id)) {
          is Pass.Halted -> return found
          is Pass.Got -> found.value?.let(existing::add)
        }
      }
      return Pass.Got(existing.inErasureOrder())
    }

    private suspend fun list(): Pass<List<SyncFile>> =
        ledger.settle(drive.call { list(it) }) { it.files }

    private suspend fun lookup(id: String): Pass<SyncFile?> =
        ledger.settle(drive.call { metadata(it, id) }) { it }

    private suspend fun deleteInOrder(
        files: List<SyncFile>,
        unlistedIds: Set<String>,
        reportProgress: Boolean,
    ): Pass<Unit> {
      val ordered = files.inErasureOrder()
      val byId = ordered.associateBy { it.fileId }
      val ids = ordered.map { it.fileId } + unlistedIds
      var done = 0
      val outcome =
          drive.deleteFiles(ids) { id ->
            byId[id]?.let(ledger::count)
            done++
            if (reportProgress) progress(done.toFloat() / ids.size)
            if (!firstDeleteReached) {
              firstDeleteReached = true
              checkpoints.reached(SyncCheckpoint.ErasureStep(FIRST_DELETE_STEP))
            }
          }
      return when (outcome) {
        is FileDeletion.Done -> Pass.Got(Unit)
        is FileDeletion.Failed ->
            ledger.halted(outcome.status, remaining = ids.size - outcome.deleted)
      }
    }
  }
}
