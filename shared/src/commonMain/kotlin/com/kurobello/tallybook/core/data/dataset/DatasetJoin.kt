package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.JoinTarget
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.model.sync.joinTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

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

  class TargetChanged : JoinFailure("Drive no longer names the dataset that was to be joined")

  /**
   * The files were written by a newer app: the join was undone, and no retry can change that.
   * [files] are the IDs of the target's files in the listing the join was made from.
   */
  class UpdateRequired(val files: Set<String>) :
      JoinFailure("The dataset's Drive files need a newer app")
}

/**
 * The target comes from this run's listing, never from the request or an attempt that was killed: a
 * lower dataset that appeared since the offer makes the requested one one that cannot be joined.
 */
private suspend fun OwnerDrive.requireTarget(owner: Dataset.Google): Set<String> {
  val files = listOrThrow().files
  if (joinTarget(files, SYNC_FILE_FORMAT_VERSION) != JoinTarget.Dataset(owner.id)) {
    throw JoinFailure.TargetChanged()
  }
  return files.fileIdsOf(owner.id)
}

/**
 * A cancellation, a changed target (the caller inspects again) or files that need a newer app (the
 * caller says so): none is a failure to report, and the newer-format event already says why.
 */
private fun Exception.isExpected(): Boolean =
    this is CancellationException ||
        this is JoinFailure.TargetChanged ||
        this is JoinFailure.UpdateRequired

/** What an unrecorded file of the target's ID is. */
private enum class EarlierAttempt {
  None,
  CompletedBuild,
  StaleBuildDiscarded,
}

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
    internal val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
    private val telemetry: SyncTelemetry = SyncTelemetry.None,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) {
  /**
   * [withGuest] is false while another account holds the claim on the guest data: the join then
   * builds the dataset from Drive alone and retains it without a claim.
   */
  @Suppress("TooGenericExceptionCaught")
  suspend fun run(scope: TransitionScope, owner: Dataset.Google, withGuest: Boolean) {
    telemetry.breadcrumb(SyncBreadcrumb.Join)
    try {
      join(scope, owner, withGuest)
    } catch (error: Exception) {
      if (!error.isExpected()) failures.onFailure(DataOperation.DATASET_JOIN, error)
      throw error
    }
  }

  private suspend fun join(scope: TransitionScope, owner: Dataset.Google, withGuest: Boolean) {
    check((datasets.active.value as? ActiveDataset.Open)?.session?.dataset in GUEST_OR_NONE) {
      "Only the guest dataset joins"
    }
    // Before the guest closes, so a changed target leaves everything as it was.
    val targetFiles = driveFor(owner).requireTarget(owner)
    datasets.close()
    val earlier = settleEarlierAttempt(owner)
    reached(JoinStep.GuestClosed)
    var retainedOwner = false
    val guestHeldData =
        if (earlier == EarlierAttempt.CompletedBuild) {
          withGuest && guestHoldsUserData()
        } else {
          scope.onFailure { if (!retainedOwner) storage.delete(owner) }
          // A rebuilt stale file never takes the guest: another account holds it, or it is gone.
          buildOrUndo(owner, withGuest && earlier == EarlierAttempt.None, targetFiles).also {
            reached(JoinStep.Ready)
          }
        }
    retained.retain(owner, guestPendingErase = guestHeldData).orThrow()
    retainedOwner = true
    reached(JoinStep.Retained)
    datasets.openOrThrow(owner)
    reached(JoinStep.Opened)
  }

  /**
   * Builds [owner]'s file. Files that need a newer app are not a failed transition, whose Retry
   * would fail the same way forever: the file is deleted and the guest reopened here, as the
   * transition's rollback would, and [JoinFailure.UpdateRequired] ends the join quietly. The runner
   * never rolls this path back (the caller swallows the failure), so a cleanup that [join] later
   * registers with `onFailure` must also be done here.
   */
  private suspend fun buildOrUndo(
      owner: Dataset.Google,
      withGuest: Boolean,
      targetFiles: Set<String>,
  ): Boolean =
      try {
        storage.withDatabase(owner) { build(owner, it, withGuest) }
      } catch (_: PrivateApplyFailure.UpdateRequired) {
        storage.delete(owner)
        datasets
            .ensureOpen(Dataset.Guest)
            .fold(
                onSuccess = {},
                onFailure = { throw OpenFailure(Dataset.Guest, it) },
            )
        throw JoinFailure.UpdateRequired(targetFiles)
      }

  /**
   * A file of [owner]'s ID that no record names is an earlier attempt of this same join, since the
   * ID is the account's dataset. With no verified base and nothing staged (applied files do not
   * count: they only hold rows that are still on Drive):
   * - `building` is abandoned, and is deleted under the rule of `DatasetRecovery`;
   * - `ready` and owned by the joining account is a completed build that a kill left before the
   *   record was written. [join] already checked against a fresh listing that this dataset is still
   *   the join target. It is adopted, except under [discardIfGuestWentElsewhere].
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
      state.ownerSubject != owner.subject -> throw JoinFailure.EarlierAttemptKept()
      discardIfGuestWentElsewhere(owner) -> EarlierAttempt.StaleBuildDiscarded
      else -> EarlierAttempt.CompletedBuild
    }
  }

  /**
   * The second and last exception to "a `ready` dataset file is never deleted automatically" (the
   * first is [DatasetConvergence]): the completed build of [owner] is deleted, sidecars first, and
   * the join rebuilds from Drive alone. The guest data goes to exactly one account, and the build
   * already merged rows the guest has since given to another account; adopting it would copy them
   * into this one too. The caller has checked that the build is `ready`, owned by the joining
   * account, with no verified base and nothing staged, and that a fresh listing still names it as
   * the join target. Here, in the same run, ALL of these must also hold:
   * 1. The per-account store was read and no record of any account names the dataset ID.
   * 2. Another account holds the guest claim, or the guest database is gone.
   *
   * Nothing exists only in the file: it was never opened as a session (so it holds only Drive's
   * rows and guest rows), Drive still holds the former, and the guest file or the other account
   * holds the latter.
   */
  private suspend fun discardIfGuestWentElsewhere(owner: Dataset.Google): Boolean {
    val store = (retained.state.first() as? DataOutcome.Success)?.data
    val discard =
        store != null &&
            !store.names(owner.id) &&
            (store.claimed?.let { it.dataset.subject != owner.subject } == true ||
                !storage.exists(Dataset.Guest))
    if (discard) storage.delete(owner)
    return discard
  }

  private suspend fun guestHoldsUserData(): Boolean =
      storage.withGuest(ifMissing = { false }) {
        it.database.hasUserData(storage.dispatcher, failures).orThrow()
      }

  /** Returns whether the guest held data that moved, which is what arms the guest erase. */
  private suspend fun build(owner: Dataset.Google, db: AssociationDb, withGuest: Boolean): Boolean {
    db.state.create(owner.subject, AssociationState.Building)
    reached(JoinStep.Building)
    storage.prepare(changeClock, db).orThrow()
    val currentBases =
        PrivateDriveApply(
                owner = owner,
                db = db,
                drive = driveFor(owner),
                clock = changeClock,
                codec = codec,
                checkpoints = checkpoints,
                telemetry = telemetry,
                failures = failures,
            )
            .run()
    reached(JoinStep.Applied)
    val moved = if (withGuest) mergeGuest(db) else null
    reached(JoinStep.GuestMerged)
    db.state.recordListing(currentBases)
    db.state.markAssociationReady(moved ?: AssociationCounts(0, 0, 0))
    return moved != null
  }

  /**
   * Merges the guest into the dataset the files built and repairs the result; `null` when the guest
   * holds only predefined data, which needs no merge.
   */
  private suspend fun mergeGuest(db: AssociationDb): AssociationCounts? {
    if (!guestHoldsUserData()) return null
    val captured = storage.captureGuest().orThrow()
    mergeCapturedInto(captured, db, storage, changeClock)
    return countsOf(captured)
  }

  private suspend fun reached(step: JoinStep) = checkpoints.reached(step.checkpoint)

  private companion object {
    val GUEST_OR_NONE: Set<Dataset?> = setOf(Dataset.Guest, null)
  }
}
