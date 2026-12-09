package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.REPEATED_FAILURE_STREAK
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.listingInput
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.model.sync.analyze
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** The checkpoints of a convergence, numbered from [AssociationSteps.CONVERGE]. */
private enum class ConvergeStep {
  Closed,
  Building,
  Applied,
  Merged,
  Ready,
  Switched,
  Opened;

  val checkpoint = AssociationStep(AssociationSteps.CONVERGE.first + ordinal)
}

// One class per reason: the reporter dedupes by exception type, and the messages are fixed so a
// report never carries a file ID or content.
internal sealed class ConvergenceFailure(message: String) : IllegalStateException(message) {
  class EarlierAttemptKept :
      ConvergenceFailure("Kept an earlier file of the winning dataset that holds progress")
}

/** [loser] is the open, retained dataset that folds into the lower [winner]. */
private class Convergence(val loser: Dataset.Google, val winner: Dataset.Google)

/** What the loser's database gives the winner: its rows and the Drive files it already holds. */
private class FormerDataset(val rows: List<SyncAggregate>, val files: Map<String, SyncFileKind>)

/**
 * Decision P2: two datasets created by an association race converge into the one with the lower ID.
 * The device on the higher one builds the winner's database privately from Drive, merges its own
 * rows into it, repairs the result, switches the retained record to it in one write and deletes its
 * former local file. Its former Drive files stay where they are: the winner's database records them
 * as applied, which makes them absorbed files that a verified winner base deletes (decision P2,
 * task21).
 *
 * Like every transition it must only be started with the app in the foreground: closing the session
 * completes only once the shell leaves composition ([DatasetConvergenceTrigger]).
 */
@Suppress("LongParameterList")
internal class DatasetConvergence(
    private val transitions: DatasetTransitions,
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
  private val streak = FailureStreak(telemetry)

  /**
   * Converges the open dataset into [winner], or into a lower one if Drive now shows it; does
   * nothing when the request is stale. The result is `null` when the run failed.
   */
  fun converge(winner: DatasetId): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.Converge) { run(this, winner) }

  @Suppress("TooGenericExceptionCaught")
  private suspend fun run(scope: TransitionScope, requested: DatasetId) {
    try {
      perform(scope, requested)
      streak.succeeded()
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_CONVERGE, error)
      streak.failed(requested)
      throw error
    }
  }

  private suspend fun perform(scope: TransitionScope, requested: DatasetId) {
    resumeSwitch()
    val plan = revalidate(requested) ?: return
    var created = false
    scope.onFailure { settleAfterFailure(plan, created) }
    telemetry.breadcrumb(SyncBreadcrumb.Converge)
    datasets.close()
    storage.discardEarlierAttempt(plan.winner)
    reached(ConvergeStep.Closed)
    created = true
    storage.withDatabase(plan.winner) { build(plan, it) }
    reached(ConvergeStep.Ready)
    retained.convergeTo(from = plan.loser, to = plan.winner).orThrow()
    reached(ConvergeStep.Switched)
    finishSwitch(plan.loser.id, plan.winner)
    reached(ConvergeStep.Opened)
  }

  /**
   * A record that still names a former dataset was switched by a convergence that failed before its
   * local file was deleted: finish that first, then judge the request against what is open.
   */
  private suspend fun resumeSwitch() {
    val record = (retained.record.first().orThrow()) ?: return
    val formerId = record.convergedFrom ?: return
    // Opening a file that is gone would create a new, empty dataset under the retained ID.
    if (!storage.exists(record.dataset)) throw DataError.RetainedDatasetFileMissing()
    datasets.ensureOpenOrThrow(record.dataset)
    finishSwitch(formerId, record.dataset)
  }

  /**
   * The convergence the open dataset needs now, `null` for a stale request: the open session must
   * be the retained Google dataset, the request lower than it, and a fresh listing must still show
   * a lower dataset, whose lowest ID wins whatever was requested.
   */
  private suspend fun revalidate(requested: DatasetId): Convergence? {
    val session = (datasets.active.value as? ActiveDataset.Open)?.session
    val loser =
        (session?.dataset as? Dataset.Google)?.takeIf {
          requested < it.id && retained.record.first().orThrow()?.dataset == it
        }
    return if (session == null || loser == null) {
      null
    } else {
      lowerDataset(loser, storage.of(session.scope.get<TallybookDatabase>()))?.let {
        Convergence(loser, Dataset.Google(it, loser.subject))
      }
    }
  }

  private suspend fun lowerDataset(loser: Dataset.Google, db: AssociationDb): DatasetId? {
    val files = driveFor(loser).listOrThrow().files
    val decision = analyze(db.state.readTransaction { listingInput(files, loser.id) })
    return (decision as? ListingDecision.ConvergeTo)?.winner
  }

  private suspend fun build(plan: Convergence, db: AssociationDb) {
    db.state.create(plan.winner.subject, AssociationState.Building)
    reached(ConvergeStep.Building)
    storage.prepare(changeClock, db).orThrow()
    val currentBases =
        PrivateDriveApply(
                owner = plan.winner,
                db = db,
                drive = driveFor(plan.winner),
                clock = changeClock,
                codec = codec,
                checkpoints = checkpoints,
                telemetry = telemetry,
                failures = failures,
            )
            .run()
    reached(ConvergeStep.Applied)
    val former = storage.withDatabase(plan.loser) { storage.readFormer(it) }
    mergeCapturedInto(former.rows, db, storage, changeClock)
    storage.recordApplied(db, former.files)
    reached(ConvergeStep.Merged)
    db.state.recordListing(currentBases)
    db.state.markAssociationReady(countsOf(former.rows))
  }

  /** Deletes the former local file, then the flag that asks for it, then opens the winner. */
  private suspend fun finishSwitch(formerId: DatasetId, winner: Dataset.Google) {
    storage.delete(Dataset.Google(formerId, winner.subject))
    retained.clearConvergedFrom(winner.subject).orThrow()
    datasets.ensureOpenOrThrow(winner)
  }

  /**
   * Leaves one retained dataset open. Before the record switched that is the loser, and the
   * winner's file is deleted when this run created it; after it, the winner. An unreadable record
   * leaves every file alone: startup recovery decides from the record.
   */
  private suspend fun settleAfterFailure(plan: Convergence, created: Boolean) {
    val record = (retained.record.first() as? DataOutcome.Success)?.data ?: return
    if (record.dataset == plan.winner) {
      datasets.ensureOpen(plan.winner)
    } else {
      if (created) storage.delete(plan.winner)
      datasets.ensureOpen(plan.loser)
    }
  }

  private suspend fun reached(step: ConvergeStep) = checkpoints.reached(step.checkpoint)
}

private class FailureStreak(private val telemetry: SyncTelemetry) {
  // Touched only under the transition lock, so one run at a time.
  private var winner: DatasetId? = null
  private var count = 0

  fun succeeded() {
    winner = null
    count = 0
  }

  /** Counts a failure of the same winner as the one before; the third raises the event once. */
  fun failed(requested: DatasetId) {
    count = if (winner == requested) count + 1 else 1
    winner = requested
    if (count == REPEATED_FAILURE_STREAK) {
      telemetry.event(
          SyncReport(
              SyncEventKey.REPEATED_FAILURE,
              reason = SyncReasonCode.UNKNOWN,
              counts = mapOf(SyncCountKey.FAILURE_STREAK to count),
          )
      )
    }
  }
}

/**
 * The single exception to "a `ready` file is never deleted automatically" (see [DatasetRecovery]):
 * an unrecorded file of the winner's ID is an earlier attempt of this convergence, killed after it
 * was marked `ready` and before the record switched. It is deleted and rebuilt, because it was
 * never opened as a session ([ActiveDatasetController] refuses it while `building`, and only the
 * record switch that follows `ready` lets it open), so it holds only rows that are still on Drive
 * or still in the retained, untouched loser; the loser may have changed since, and its file is
 * deleted at the end, so adopting the old file would lose those edits.
 *
 * Reachable only through a [Convergence], which [revalidate] builds in the same run after checking
 * that the open session is the loser, that the retained record names it and that a fresh listing
 * gives `ConvergeTo(winner)` with a winner lower than the loser. Even then the file is deleted only
 * if it is readable, owned by the same subject, has no verified base and nothing staged; otherwise
 * nothing is touched and the run fails.
 */
private suspend fun AssociationStorage.discardEarlierAttempt(winner: Dataset.Google) {
  if (!exists(winner)) return
  val state = readSyncState(winner)
  val untouched =
      state == null ||
          state.ownerSubject != winner.subject ||
          state.verifiedBaseFileId != null ||
          state.staged != null
  if (untouched) throw ConvergenceFailure.EarlierAttemptKept()
  delete(winner)
}

/**
 * The Drive files the loser applied, its own published ones included, and the upload it had staged:
 * every one of their rows is in the loser's rows, so once those are in the winner they are files
 * whose content the winner's database holds.
 */
private suspend fun AssociationStorage.readFormer(former: AssociationDb): FormerDataset {
  val rows = capture(former).orThrow()
  val (applied, staged) = former.state.readTransaction { appliedFiles() to current()?.staged }
  return FormerDataset(rows, applied + listOfNotNull(staged?.let { it.fileId to it.kind }))
}

private suspend fun AssociationStorage.recordApplied(
    db: AssociationDb,
    files: Map<String, SyncFileKind>,
) {
  withContext(dispatcher) {
    db.database.transaction { with(db.state) { this@transaction.recordApplied(files) } }
  }
}

private suspend fun ActiveDatasetController.ensureOpenOrThrow(dataset: Dataset.Google) {
  ensureOpen(dataset).fold(onSuccess = {}, onFailure = { throw OpenFailure(dataset, it) })
}
