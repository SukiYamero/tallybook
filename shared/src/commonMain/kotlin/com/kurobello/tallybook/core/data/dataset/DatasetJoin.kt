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
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.JoinTarget
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncMerge
import com.kurobello.tallybook.core.model.sync.SyncState
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.model.sync.joinTarget
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

// A listing that vanishes under the join (another device compacted) is read again this many times.
private const val MAX_RELISTS = 3

/** The checkpoints of a join, numbered from [AssociationSteps.JOIN]. */
private enum class JoinStep {
  GuestClosed,
  Building,
  Applied,
  GuestMerged,
  Ready,
  Retained,
  Opened;

  val checkpoint = AssociationStep(AssociationSteps.JOIN.first + ordinal)
}

// One class per reason: the reporter dedupes by exception type, and the messages are fixed so a
// report never carries a file ID or content.
internal sealed class JoinFailure(message: String) : IllegalStateException(message) {
  class EarlierAttemptKept :
      JoinFailure("Kept an earlier dataset file that is not an abandoned build")

  class TargetChanged : JoinFailure("Drive no longer names the dataset of the earlier build")

  class ListingFailed : JoinFailure("Drive could not be listed with a server time")

  class NotJoinable : JoinFailure("The listing no longer allows joining the dataset")

  class ApplyStopped : JoinFailure("Applying the dataset's files did not complete")

  class Unapplied : JoinFailure("Files were still unapplied after the apply")

  class Relisted : JoinFailure("The listing kept changing while the files were applied")
}

/** The target comes from this run's listing, never from the attempt that was killed. */
private suspend fun OwnerDrive.requireTarget(owner: Dataset.Google) {
  val target = joinTarget(listing().files, SYNC_FILE_FORMAT_VERSION)
  if (target != JoinTarget.Dataset(owner.id)) throw JoinFailure.TargetChanged()
}

// An unreadable file has no state.
@Suppress("TooGenericExceptionCaught")
private suspend fun AssociationStorage.readSyncState(owner: Dataset.Google): SyncState? =
    try {
      withDatabase(owner) { it.state.readTransaction { current() } }
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      null
    }

/** What an unrecorded file of the target's ID is. */
private enum class EarlierAttempt {
  None,
  CompletedBuild,
}

/** The files a listing leaves to apply and the bases it names as current. */
private class JoinPlan(val toApply: List<SyncFile.Recognized>, val currentBases: List<String>)

private fun ListingDecision.joinPlan(): JoinPlan =
    when (this) {
      is ListingDecision.Ready -> JoinPlan(toApply, currentBases)
      is ListingDecision.NeedsFirstBase -> JoinPlan(toApply, emptyList())
      else -> throw JoinFailure.NotJoinable()
    }

private suspend fun OwnerDrive.listing(): Listing =
    when (val call = call { list(it) }) {
      is DriveCall.NoToken -> throw JoinFailure.ListingFailed()
      is DriveCall.Completed ->
          when (val result = call.result) {
            is GoogleApiResult.Failure -> throw JoinFailure.ListingFailed()
            is GoogleApiResult.Success -> result.value
          }
    }

private suspend fun plan(owner: Dataset.Google, db: AssociationDb, listing: Listing): JoinPlan =
    analyze(db.state.readTransaction { listingInput(listing.files, owner.id) }).joinPlan()

/**
 * Joining an account whose Drive already holds a dataset (decision D2 for an existing dataset): the
 * device builds its local copy in a private `building` file by applying every Drive file, merges
 * this phone's guest data into it, repairs what the merge brought, and only then retains and opens
 * it. A failure before the record is written deletes the new file and leaves the guest untouched;
 * the guest file is erased later by [GuestEraser], once the moved rows are in an acknowledged
 * change file.
 *
 * Like every association run it must only be started from the person's tap (see
 * [DatasetAssociation]).
 */
@Suppress("LongParameterList")
internal class DatasetJoin(
    private val datasets: ActiveDatasetController,
    private val retained: RetainedDatasetRepository,
    private val storage: AssociationStorage,
    private val changeClock: ChangeClock,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
    private val codec: SyncCodec,
    private val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
    private val telemetry: SyncTelemetry = SyncTelemetry.None,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) {
  @Suppress("TooGenericExceptionCaught")
  suspend fun run(scope: TransitionScope, owner: Dataset.Google) {
    telemetry.breadcrumb(SyncBreadcrumb.Join)
    try {
      join(scope, owner)
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_JOIN, error)
      throw error
    }
  }

  private suspend fun join(scope: TransitionScope, owner: Dataset.Google) {
    check((datasets.active.value as? ActiveDataset.Open)?.session?.dataset in GUEST_OR_NONE) {
      "Only the guest dataset joins"
    }
    datasets.close()
    val earlier = settleEarlierAttempt(owner)
    reached(JoinStep.GuestClosed)
    var retainedOwner = false
    val guestHeldData =
        if (earlier == EarlierAttempt.CompletedBuild) {
          guestHoldsUserData()
        } else {
          scope.onFailure { if (!retainedOwner) storage.delete(owner) }
          storage.withDatabase(owner) { build(owner, it) }.also { reached(JoinStep.Ready) }
        }
    retained.retain(owner, guestPendingErase = guestHeldData).orThrow()
    retainedOwner = true
    reached(JoinStep.Retained)
    datasets.openOrThrow(owner)
    reached(JoinStep.Opened)
  }

  /**
   * A file of [owner]'s ID that no record names is an earlier attempt of this same join, since the
   * ID is the account's dataset. With no verified base and nothing staged (applied files do not
   * count: they only hold rows that are still on Drive):
   * - `building` is abandoned, and is deleted under the rule of `DatasetRecovery`;
   * - `ready` and owned by the joining account is a completed build that a kill left before the
   *   record was written. It is never deleted: it is adopted, only against a fresh listing that
   *   still names this dataset as the join target.
   *
   * Anything else is never touched and the join fails.
   */
  private suspend fun settleEarlierAttempt(owner: Dataset.Google): EarlierAttempt {
    if (!storage.exists(owner)) return EarlierAttempt.None
    val state = storage.readSyncState(owner)
    val untouched = state == null || state.verifiedBaseFileId != null || state.staged != null
    return when {
      untouched -> throw JoinFailure.EarlierAttemptKept()
      state.association == AssociationState.Building -> {
        storage.delete(owner)
        EarlierAttempt.None
      }
      state.ownerSubject == owner.subject -> {
        driveFor(owner).requireTarget(owner)
        EarlierAttempt.CompletedBuild
      }
      else -> throw JoinFailure.EarlierAttemptKept()
    }
  }

  private suspend fun guestHoldsUserData(): Boolean =
      storage.withGuest(ifMissing = { false }) {
        it.database.hasUserData(storage.dispatcher, failures).orThrow()
      }

  /** Returns whether the guest held data that moved, which is what arms the guest erase. */
  private suspend fun build(owner: Dataset.Google, db: AssociationDb): Boolean {
    db.state.create(owner.subject, AssociationState.Building)
    reached(JoinStep.Building)
    storage.prepare(changeClock, db).orThrow()
    val currentBases = applyDriveFiles(owner, db)
    reached(JoinStep.Applied)
    val moved = mergeGuest(db)
    reached(JoinStep.GuestMerged)
    db.state.recordListing(currentBases)
    db.state.markAssociationReady(moved ?: AssociationCounts(0, 0, 0))
    return moved != null
  }

  /** Lists, releases quarantines that Google's time has passed, analyzes and applies. */
  private suspend fun applyDriveFiles(owner: Dataset.Google, db: AssociationDb): List<String> {
    val drive = driveFor(owner)
    val applier =
        SyncApplier(
            fetcher = SyncFileFetcher(drive, codec),
            localStore = db.local,
            stateStore = db.state,
            clock = changeClock,
            checkpoints = checkpoints,
            telemetry = telemetry,
            failures = failures,
            repairs = SyncRepairs::run,
        )
    repeat(MAX_RELISTS + 1) {
      applyListing(owner, db, drive, applier)?.let {
        return it
      }
    }
    throw JoinFailure.Relisted()
  }

  /** The current bases once everything the listing named is applied; `null`: list again. */
  private suspend fun applyListing(
      owner: Dataset.Google,
      db: AssociationDb,
      drive: OwnerDrive,
      applier: SyncApplier,
  ): List<String>? {
    val listing = drive.listing()
    val serverTime = listing.serverTime ?: throw JoinFailure.ListingFailed()
    db.state.releaseFutureStamps(StampBound.limit(serverTime).toEpochMilliseconds())
    val kinds =
        listing.files.filterIsInstance<SyncFile.Recognized>().associate { it.fileId to it.kind }
    return when (applier.apply(plan(owner, db, listing).toApply, serverTime, kinds)) {
      is ApplyResult.Applied,
      ApplyResult.NothingToApply -> settledBases(owner, db, listing)
      ApplyResult.Relist -> null
      is ApplyResult.Paused,
      is ApplyResult.DriveFailure,
      ApplyResult.LocalFailure -> throw JoinFailure.ApplyStopped()
    }
  }

  private suspend fun settledBases(
      owner: Dataset.Google,
      db: AssociationDb,
      listing: Listing,
  ): List<String> {
    val after = plan(owner, db, listing)
    if (after.toApply.isNotEmpty()) throw JoinFailure.Unapplied()
    return after.currentBases
  }

  /**
   * Merges the guest into the dataset the files built and repairs the result; `null` when the guest
   * holds only predefined data, which needs no merge. The merge is verified before the repairs
   * rewrite anything: the dataset must hold exactly the merge of what Drive gave it and what the
   * guest captured, with only the `SEED` rows restamped.
   */
  private suspend fun mergeGuest(db: AssociationDb): AssociationCounts? {
    if (!guestHoldsUserData()) return null
    val captured = storage.captureGuest().orThrow()
    val held = withContext(storage.dispatcher) { db.database.selectAllAggregates() }
    val expected = SyncMerge.merge(held.associateBy { it.key }, captured.asSequence()).aggregates
    db.local.mergeIn(captured.asSequence()).orThrow()
    storage.prepare(changeClock, db).orThrow()
    val restamped = db.local.restampForSync(changeClock).orThrow()
    verifyCopy(expected.values.toList(), restamped, db, storage.dispatcher)
    db.local.runRepairs(changeClock, SyncRepairs::run).orThrow()
    return countsOf(captured)
  }

  private suspend fun reached(step: JoinStep) = checkpoints.reached(step.checkpoint)

  private companion object {
    val GUEST_OR_NONE: Set<Dataset?> = setOf(Dataset.Guest, null)
  }
}
