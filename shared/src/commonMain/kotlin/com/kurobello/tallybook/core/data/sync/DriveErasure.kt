package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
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
import com.kurobello.tallybook.core.model.sync.sanitizeDeviceName
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.delay

/** Why an erasure of the owner's Drive files stopped before the listing was proven empty. */
enum class DriveErasureReason {
  Offline,
  ConsentRequired,
  PermissionDenied,
  RateLimited,
  StillListed,

  /** The erase marker could not be proven on Drive, so no file may be deleted or called gone. */
  MarkerMissing,
  DriveFull,
  Unknown,
}

/**
 * How an erasure ended. [deleted] counts the Tallybook data files it removed; the temporary files
 * of the Drive access check are counted apart in [accessChecks] so they never read as the person's
 * data, and [markers] is how many erase markers are on Drive once the plan's own is (never
 * deleted). [Incomplete.remaining] is how many files were known to be left: the ones a failed
 * delete pass did not reach, or the last verification's finds; `0` when a failed call left it
 * unknown.
 */
internal sealed interface DriveErasureResult {
  data class Erased(val deleted: Int, val accessChecks: Int = 0, val markers: Int = 0) :
      DriveErasureResult

  data class Incomplete(
      val reason: DriveErasureReason,
      val deleted: Int,
      val remaining: Int,
      val accessChecks: Int = 0,
      val markers: Int = 0,
  ) : DriveErasureResult
}

private const val MAX_ROUNDS = 3
private val LOCAL_STORAGE_FAILURE = SyncStatus.Failed("local_storage", retryable = true)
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
        DriveErasureReason.MarkerMissing to SyncReasonCode.MARKER_MISSING,
        DriveErasureReason.DriveFull to SyncReasonCode.DRIVE_FULL,
    )

internal fun SyncStatus.toErasureReason(): DriveErasureReason =
    when (this) {
      SyncStatus.Offline -> DriveErasureReason.Offline
      SyncStatus.ConsentRequired -> DriveErasureReason.ConsentRequired
      SyncStatus.DriveFull -> DriveErasureReason.DriveFull
      is SyncStatus.Failed -> reasonByFailureCode[reason] ?: DriveErasureReason.Unknown
      else -> DriveErasureReason.Unknown
    }

private fun SyncFile.isAccessCheck(): Boolean =
    this is SyncFile.Unrecognized && kindValue == ACCESS_CHECK_KIND

/**
 * What an erasure of [deletable] may delete, in order: current bases, then those a listed base
 * supersedes, then changes, then the files that name no dataset, then everything else of a frozen
 * dataset. An erasure interrupted halfway leaves other devices a dataset without a base, which they
 * read as "backups missing", never a healthy-looking one.
 *
 * A marker of any kind or version is never in the result, and neither is a file of a dataset
 * outside [deletable]: that is another device's new dataset.
 */
private fun List<SyncFile>.inErasureOrder(deletable: Set<DatasetId>): List<SyncFile> {
  val allowed: Set<DatasetId?> = deletable + null
  val erasable = filterNot { it.isEraseMarkerFile() }.filter { it.namedDataset() in allowed }
  val bases =
      erasable.filterIsInstance<SyncFile.Recognized>().filter { it.kind == SyncFileKind.Base }
  val superseded = bases.flatMapTo(HashSet()) { it.supersedes }
  val (protection, current) = bases.partition { it.fileId in superseded }
  val changes =
      erasable.filterIsInstance<SyncFile.Recognized>().filter { it.kind == SyncFileKind.Change }
  val ranked = current + protection + changes
  val rankedIds = ranked.mapTo(HashSet()) { it.fileId }
  val (noDataset, others) =
      erasable.filter { it.fileId !in rankedIds }.partition { it.namedDataset() == null }
  return ranked + noDataset + others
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

/** What one try at creating the marker came to. */
private sealed interface MarkerAttempt {
  /** Drive has the file: created now, or by an earlier run (a retried create is `Conflict`). */
  data object Written : MarkerAttempt

  data object StorageFull : MarkerAttempt

  data class Failed(val status: SyncStatus) : MarkerAttempt
}

/** How one verification round ended. */
private sealed interface ErasureVerdict {
  data class Settled(val outcome: Pass<DriveErasureResult.Erased>) : ErasureVerdict

  data class StillThere(val count: Int) : ErasureVerdict

  data object MarkerRewritten : ErasureVerdict
}

/** What a verification check found still on Drive, and the markers its listing showed. */
private class Found(val files: List<SyncFile>, val markers: List<SyncFile.EraseMarker>)

/** How many files a verification round found and deleted, and the markers it saw. */
private class Round(val found: Int, val markers: List<SyncFile.EraseMarker>)

/** What one erasure has done so far, and where it reports it. */
private class ErasureLedger(private val telemetry: SyncTelemetry) {
  var listedData = 0
  var markers = 0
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

  fun erased() = DriveErasureResult.Erased(deleted, accessChecks, markers)

  fun incomplete(reason: DriveErasureReason, remaining: Int) =
      DriveErasureResult.Incomplete(reason, deleted, remaining, accessChecks, markers)

  fun stillListed(remaining: Int): Pass<Nothing> {
    step = SyncStep.ERASE_VERIFY
    return Pass.Halted(incomplete(DriveErasureReason.StillListed, remaining))
  }

  fun markerMissing(): Pass<Nothing> =
      Pass.Halted(incomplete(DriveErasureReason.MarkerMissing, remaining = 0))

  fun driveFull(): Pass<Nothing> =
      Pass.Halted(incomplete(DriveErasureReason.DriveFull, remaining = 0))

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
                    SyncCountKey.MARKERS to result.markers,
                ),
        )
    )
  }
}

/**
 * Deletes every Tallybook file of the datasets of an [ErasePlan] from the owner's `appDataFolder`
 * and proves the listing holds none: the Drive half of a Google erasure. The first thing it does is
 * to write the plan's erase marker, read it back by ID, so every device that lists afterwards sees
 * that the datasets were erased on purpose; nothing is deleted before that read-back, and a marker
 * is never deleted, of any kind or version. A file that names a dataset outside the plan is another
 * device's new dataset and is left alone; a file that names none (an unknown kind, the Drive access
 * check) goes with the rest. Files without a `tallybookKind` are never listed by the remote, so
 * they are never touched.
 *
 * A repeated run finishes an interrupted one: it probes the plan's marker ID, so it never writes a
 * second marker for a plan whose marker exists, and it deletes what is left of the plan's datasets.
 *
 * Drive's listing can lag behind a delete, so a listed file counts as left only if a lookup by ID
 * still finds it, and a clean result is confirmed by a second pass after [verificationGap]. A clean
 * result also re-reads the markers: if none lists or probes as naming every planned dataset any
 * more (the person deleted the app's hidden data in Google's settings meanwhile) the marker is
 * written again once, under a new ID, and the verification repeats.
 *
 * Guarantee and residual (there is no distributed lock, no conditional create and no fence on
 * Drive): `Erased` is returned only after two empty listings, [verificationGap] apart, plus lookups
 * by ID. A device that listed before the marker existed and uploads after the last empty listing
 * leaves a file this run cannot know of; every listing hides it (its dataset is marked) and the
 * first device of the account that lists afterwards removes it. It stays only if no device of the
 * account ever lists again, and it can never resurrect data.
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
   * the first deletion pass that is done. [onRoomFreed] records that the plan's one pre-marker
   * delete is being used and answers whether it was stored; when it was not, nothing is deleted.
   */
  suspend fun erase(
      plan: ErasePlan,
      extraIds: Set<String>,
      stamp: EraseStamp,
      progress: (Float) -> Unit = {},
      onRoomFreed: suspend () -> Boolean = { true },
  ): DriveErasureResult = Run(plan, extraIds, stamp, progress, onRoomFreed).execute()

  @Suppress("TooManyFunctions") // One run is one flow; its steps share the ledger and the plan.
  private inner class Run(
      private val plan: ErasePlan,
      private val extraIds: Set<String>,
      private val stamp: EraseStamp,
      private val progress: (Float) -> Unit,
      private val onRoomFreed: suspend () -> Boolean,
  ) {
    private val ledger = ErasureLedger(telemetry)
    private var markerId = plan.markerFileId
    private var firstDeleteReached = false
    private val freedBeforeMarker = HashSet<String>()

    suspend fun execute(): DriveErasureResult {
      ledger.enter(SyncStep.ERASE_LIST)
      val outcome =
          list()
              .andThen { listing ->
                val erasable = listing.files.inErasureOrder(plan.deletableIds)
                ledger.listedData = erasable.count { !it.isAccessCheck() }
                writeMarkerFirst(listing).andThen {
                  ledger.markers = 1
                  checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.DriveMarker))
                  ledger.enter(SyncStep.ERASE_DELETE)
                  val remaining = erasable.filter { it.fileId !in freedBeforeMarker }
                  val unlisted =
                      extraIds - markerIds() - listing.files.mapTo(HashSet()) { it.fileId }
                  deleteInOrder(remaining, unlisted, reportProgress = true)
                }
              }
              .andThen { verify() }
      return when (outcome) {
        is Pass.Got -> outcome.value
        is Pass.Halted -> outcome.result.also(ledger::report)
      }
    }

    private fun markerIds() = setOf(plan.markerFileId, markerId)

    private fun SyncFile?.namesPlan(): Boolean =
        (this as? SyncFile.EraseMarker)?.datasetIds?.containsAll(plan.frozenIds) == true

    /** The marker is on Drive and names every planned dataset, or nothing has been deleted yet. */
    private suspend fun writeMarkerFirst(listing: Listing): Pass<Unit> =
        lookup(markerId).andThen { existing ->
          when {
            existing == null ->
                writeMarker(
                    markerId,
                    listing.serverTime ?: stamp.erasedAt,
                    room = listing.takeUnless { plan.roomFreed },
                )
            existing.namesPlan() -> Pass.Got(Unit)
            else -> ledger.markerMissing()
          }
        }

    /**
     * Creates the marker and reads it back by ID. When Drive is full and [room] is given, one
     * change file of a planned dataset is deleted (never a base, so no dataset loses its base
     * before the marker exists) and the create is tried once more. [room] is given only while the
     * plan has not used its one such delete, which is recorded before the delete is sent.
     */
    private suspend fun writeMarker(id: String, erasedAt: Instant, room: Listing?): Pass<Unit> =
        when (val attempt = createMarker(id, erasedAt)) {
          MarkerAttempt.Written ->
              lookup(id).andThen { if (it.namesPlan()) Pass.Got(Unit) else ledger.markerMissing() }
          is MarkerAttempt.Failed -> ledger.halted(attempt.status, remaining = 0)
          MarkerAttempt.StorageFull ->
              if (room == null) {
                ledger.driveFull()
              } else {
                makeRoom(room).andThen { writeMarker(id, erasedAt, room = null) }
              }
        }

    private suspend fun createMarker(id: String, erasedAt: Instant): MarkerAttempt {
      val data = EraseMarkerData(plan.frozenIds, erasedAt, sanitizeDeviceName(stamp.device))
      return when (val call = drive.call { createEraseMarker(it, id, data) }) {
        is DriveCall.NoToken -> MarkerAttempt.Failed(call.error.toStatus())
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Success -> MarkerAttempt.Written
              is GoogleApiResult.Failure ->
                  when (result.error) {
                    GoogleApiError.Conflict -> MarkerAttempt.Written
                    GoogleApiError.StorageFull -> MarkerAttempt.StorageFull
                    else -> MarkerAttempt.Failed(result.error.toStatus())
                  }
            }
      }
    }

    private suspend fun makeRoom(listing: Listing): Pass<Unit> {
      val victim =
          listing.files.filterIsInstance<SyncFile.Recognized>().firstOrNull {
            it.kind == SyncFileKind.Change && it.datasetId in plan.deletableIds
          }
      return when {
        victim == null -> Pass.Got(Unit)
        !onRoomFreed() -> ledger.halted(LOCAL_STORAGE_FAILURE, remaining = 0)
        else -> deleteForRoom(victim)
      }
    }

    private suspend fun deleteForRoom(victim: SyncFile): Pass<Unit> =
        when (val outcome = drive.deleteFiles(listOf(victim.fileId))) {
          is FileDeletion.Done -> {
            ledger.count(victim)
            freedBeforeMarker += victim.fileId
            Pass.Got(Unit)
          }
          is FileDeletion.Failed -> ledger.halted(outcome.status, remaining = 0)
        }

    private suspend fun verify(): Pass<DriveErasureResult.Erased> {
      var lastFound = 0
      var rounds = 0
      var canRewrite = true
      while (rounds < MAX_ROUNDS) {
        rounds++
        ledger.enter(SyncStep.ERASE_VERIFY)
        when (val verdict = verifyOnce(canRewrite)) {
          is ErasureVerdict.Settled -> return verdict.outcome
          is ErasureVerdict.StillThere -> lastFound = verdict.count
          ErasureVerdict.MarkerRewritten -> {
            canRewrite = false
            rounds--
          }
        }
      }
      return ledger.stillListed(lastFound)
    }

    private suspend fun verifyOnce(canRewrite: Boolean): ErasureVerdict =
        when (val round = verifyRound()) {
          is Pass.Halted -> ErasureVerdict.Settled(round)
          is Pass.Got ->
              if (round.value.found > 0) {
                ErasureVerdict.StillThere(round.value.found)
              } else {
                confirmClean(round.value.markers, canRewrite)
              }
        }

    /** A clean listing is final only while the marker still names every planned dataset. */
    private suspend fun confirmClean(
        markers: List<SyncFile.EraseMarker>,
        canRewrite: Boolean,
    ): ErasureVerdict =
        when (val stands = markerStands(markers)) {
          is Pass.Halted -> ErasureVerdict.Settled(stands)
          is Pass.Got ->
              when {
                stands.value -> {
                  checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.DriveClean))
                  progress(1f)
                  ErasureVerdict.Settled(Pass.Got(ledger.erased()))
                }
                !canRewrite -> ErasureVerdict.Settled(ledger.markerMissing())
                else ->
                    when (val rewrite = rewriteMarker()) {
                      is Pass.Halted -> ErasureVerdict.Settled(rewrite)
                      is Pass.Got -> ErasureVerdict.MarkerRewritten
                    }
              }
        }

    /** Whether a listed marker, or else the plan's own by ID, names every planned dataset. */
    private suspend fun markerStands(listed: List<SyncFile.EraseMarker>): Pass<Boolean> =
        if (listed.flatMapTo(HashSet()) { it.datasetIds }.containsAll(plan.frozenIds)) {
          Pass.Got(true)
        } else {
          lookup(markerId).andThen { Pass.Got(it.namesPlan()) }
        }

    private suspend fun rewriteMarker(): Pass<Unit> =
        ledger
            .settle(drive.call { generateIds(it, 1) }) { it.single() }
            .andThen { id ->
              markerId = id
              writeMarker(id, stamp.erasedAt, room = null)
            }

    /** How many files the round found and deleted; `0` means a confirmed empty listing. */
    private suspend fun verifyRound(): Pass<Round> =
        settleRound().andThen { found ->
          if (found.files.isEmpty()) {
            Pass.Got(Round(0, found.markers))
          } else {
            ledger.enter(SyncStep.ERASE_DELETE)
            deleteInOrder(found.files, emptySet(), reportProgress = false).andThen {
              Pass.Got(Round(found.files.size, found.markers))
            }
          }
        }

    /** Empty only when two checks [verificationGap] apart each find nothing. */
    private suspend fun settleRound(): Pass<Found> =
        findExisting().andThen { first ->
          if (first.files.isNotEmpty()) {
            Pass.Got(first)
          } else {
            wait(verificationGap)
            findExisting()
          }
        }

    /** Files of the plan's datasets still there, markers and foreign datasets left out. */
    private suspend fun findExisting(): Pass<Found> =
        list().andThen { listing ->
          val markers = listing.files.filterIsInstance<SyncFile.EraseMarker>()
          ledger.markers = maxOf(markers.size, 1)
          val listed = listing.files.inErasureOrder(plan.deletableIds).map { it.fileId }
          val unlisted = extraIds - markerIds() - listing.files.mapTo(HashSet()) { it.fileId }
          probe(listed + unlisted).andThen { Pass.Got(Found(it, markers)) }
        }

    private suspend fun probe(ids: List<String>): Pass<List<SyncFile>> {
      val existing = mutableListOf<SyncFile>()
      for (id in ids) {
        when (val found = lookup(id)) {
          is Pass.Halted -> return found
          is Pass.Got -> found.value?.let(existing::add)
        }
      }
      return Pass.Got(existing.inErasureOrder(plan.deletableIds))
    }

    private suspend fun list(): Pass<Listing> = ledger.settle(drive.listingRaw()) { it }

    private suspend fun lookup(id: String): Pass<SyncFile?> =
        ledger.settle(drive.call { metadata(it, id) }) { it }

    /** Deletes [ordered] as given, then [unlistedIds] by ID. */
    private suspend fun deleteInOrder(
        ordered: List<SyncFile>,
        unlistedIds: Set<String>,
        reportProgress: Boolean,
    ): Pass<Unit> {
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
              checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.FirstDelete))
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
