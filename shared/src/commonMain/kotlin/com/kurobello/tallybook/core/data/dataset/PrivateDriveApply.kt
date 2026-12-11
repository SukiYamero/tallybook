package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.ApplyResult
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncApplier
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncFileFetcher
import com.kurobello.tallybook.core.data.sync.SyncRepairs
import com.kurobello.tallybook.core.data.sync.listingInput
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.network.google.GoogleApiResult

// A listing that vanishes under the apply (another device compacted) is read again this many times.
private const val MAX_RELISTS = 3

// One class per reason: the reporter dedupes by exception type, and the messages are fixed so a
// report never carries a file ID or content. [isPermanent] is true for a dataset whose files this
// device cannot apply however often it tries (unreadable, of another owner, too large, newer
// format or schema, erased by its owner); a Drive, network or storage failure is never permanent.
internal sealed class PrivateApplyFailure(message: String, val isPermanent: Boolean = false) :
    IllegalStateException(message) {
  class ListingFailed : PrivateApplyFailure("Drive could not be listed with a server time")

  class NotApplicable :
      PrivateApplyFailure("The listing no longer allows applying the dataset's files", true)

  class ApplyBlocked :
      PrivateApplyFailure("A file of the dataset cannot be applied by this device", true)

  /**
   * Only an app update can apply the files, which is what the person is told. [files] are the
   * dataset's files in the listing whose apply stopped, which is not always the first one read.
   */
  class UpdateRequired(val files: TargetFiles) :
      PrivateApplyFailure("A file of the dataset was written by a newer app", true)

  class TargetErased :
      PrivateApplyFailure("An erase marker names the dataset that was to be applied", true)

  class ApplyStopped : PrivateApplyFailure("Applying the dataset's files did not complete")

  class Unapplied : PrivateApplyFailure("Files were still unapplied after the apply")

  class Relisted : PrivateApplyFailure("The listing kept changing while the files were applied")
}

internal suspend fun OwnerDrive.listOrThrow(): Listing =
    when (val call = listing()) {
      is DriveCall.NoToken -> throw PrivateApplyFailure.ListingFailed()
      is DriveCall.Completed ->
          when (val result = call.result) {
            is GoogleApiResult.Failure -> throw PrivateApplyFailure.ListingFailed()
            is GoogleApiResult.Success -> result.value
          }
    }

private fun ApplyResult.stopped(files: TargetFiles): PrivateApplyFailure =
    when {
      this is ApplyResult.Paused && pause == SyncPause.UpdateRequired ->
          PrivateApplyFailure.UpdateRequired(files)
      this is ApplyResult.Paused -> PrivateApplyFailure.ApplyBlocked()
      else -> PrivateApplyFailure.ApplyStopped()
    }

/** The files a listing leaves to apply and the bases it names as current. */
private class ApplyPlan(val toApply: List<SyncFile.Recognized>, val currentBases: List<String>)

private fun ListingDecision.applyPlan(): ApplyPlan =
    when (this) {
      is ListingDecision.Ready -> ApplyPlan(toApply, currentBases)
      is ListingDecision.NeedsFirstBase -> ApplyPlan(toApply, emptyList())
      else -> throw PrivateApplyFailure.NotApplicable()
    }

/**
 * Applies every Drive file of [owner]'s dataset into a private [db] that nothing else uses (the
 * `building` file of a join or a convergence): list, release the quarantines Google's time has
 * passed, analyze, apply, again while the listing changed under it. Any result but a complete apply
 * fails, and the caller deletes its building file.
 */
@Suppress("LongParameterList")
internal class PrivateDriveApply(
    private val owner: Dataset.Google,
    private val db: AssociationDb,
    private val drive: OwnerDrive,
    clock: ChangeClock,
    codec: SyncCodec,
    checkpoints: SyncCheckpoints,
    telemetry: SyncTelemetry,
    failures: DataFailureReporter,
) {
  private val applier =
      SyncApplier(
          fetcher = SyncFileFetcher(drive, codec),
          localStore = db.local,
          stateStore = db.state,
          clock = clock,
          checkpoints = checkpoints,
          telemetry = telemetry,
          failures = failures,
          repairs = SyncRepairs::run,
      )

  /** The current bases once everything the listing named is applied. */
  suspend fun run(): List<String> {
    repeat(MAX_RELISTS + 1) {
      applyListing()?.let {
        return it
      }
    }
    throw PrivateApplyFailure.Relisted()
  }

  /**
   * A marker that appeared after the analysis hides every file of the winner: building from what is
   * left would publish an empty dataset.
   */
  private fun requireNotErased(listing: Listing) {
    if (listing.erasure.names(owner.id)) throw PrivateApplyFailure.TargetErased()
  }

  /** The current bases once everything the listing named is applied; `null`: list again. */
  private suspend fun applyListing(): List<String>? {
    val listing = drive.listOrThrow().also(::requireNotErased)
    val serverTime = listing.serverTime ?: throw PrivateApplyFailure.ListingFailed()
    db.state.releaseFutureStamps(StampBound.limit(serverTime).toEpochMilliseconds())
    val kinds =
        listing.files.filterIsInstance<SyncFile.Recognized>().associate { it.fileId to it.kind }
    return when (val result = applier.apply(plan(listing).toApply, serverTime, kinds)) {
      is ApplyResult.Applied,
      ApplyResult.NothingToApply -> settledBases(listing)
      ApplyResult.Relist -> null
      is ApplyResult.Paused,
      is ApplyResult.DriveFailure,
      ApplyResult.LocalFailure -> throw result.stopped(listing.files.filesOf(owner.id))
    }
  }

  private suspend fun settledBases(listing: Listing): List<String> {
    val after = plan(listing)
    if (after.toApply.isNotEmpty()) throw PrivateApplyFailure.Unapplied()
    return after.currentBases
  }

  private suspend fun plan(listing: Listing): ApplyPlan =
      analyze(db.state.readTransaction { listingInput(listing.files, owner.id) }).applyPlan()
}
