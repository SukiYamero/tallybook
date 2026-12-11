package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.sync.ErasureView
import com.kurobello.tallybook.core.data.sync.Listing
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
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.model.sync.analyze
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

  /** A marker names the loser: its rows must not reach the winner. Carries what the sink needs. */
  class LoserErased(val erasure: ErasureView) :
      ConvergenceFailure("An erase marker names the dataset that was to be merged")
}

/** How a build ended: [Erased] is a stale request, not a failure, and leaves nothing changed. */
private enum class Build {
  Built,
  Held,
  Erased,
}

/**
 * [loser] is the open, retained dataset that folds into the lower [winner]; [winnerFiles] are the
 * IDs of the winner's files in the listing the plan was made from.
 */
private class Convergence(
    val loser: Dataset.Google,
    val winner: Dataset.Google,
    val winnerFiles: Set<String>,
)

/** The IDs of the listed files that name [dataset], whatever their kind or state. */
private fun List<SyncFile>.idsOf(dataset: DatasetId): Set<String> =
    filter {
          when (it) {
            is SyncFile.Recognized -> it.datasetId == dataset
            is SyncFile.Unrecognized -> it.datasetId == dataset
            is SyncFile.Unreadable -> it.datasetId == dataset
            is SyncFile.EraseMarker,
            is SyncFile.UnreadableMarker -> false
          }
        }
        .mapTo(mutableSetOf()) { it.fileId }

/** What the loser's database gives the winner: its rows and the Drive files it already holds. */
private class FormerDataset(val rows: List<SyncAggregate>, val files: Map<String, SyncFileKind>)

/**
 * Hands the [erasedElsewhere] sink the markers of a listing when one names a dataset about to be
 * merged away. The reaction's own guard still requires the record to name one of them.
 */
private class ErasedLoserReport(
    private val telemetry: SyncTelemetry,
    private val erasedElsewhere: ErasedElsewhereSink,
) {
  /** Whether a marker of [erasure] names [dataset] or its [former], reported when one does. */
  fun reported(dataset: Dataset.Google, former: DatasetId?, erasure: ErasureView?): Boolean {
    val named =
        erasure != null && (erasure.names(dataset.id) || (former != null && erasure.names(former)))
    if (erasure != null && named) {
      telemetry.breadcrumb(SyncBreadcrumb.ErasedElsewhere)
      erasedElsewhere.requested(
          dataset,
          erasure.erasedIds,
          erasure.deviceFor(dataset.id) ?: former?.let(erasure::deviceFor),
      )
    }
    return named
  }
}

/**
 * Two datasets created by an association race converge into the one with the lower ID. The device
 * on the higher one builds the winner's database privately from Drive, merges its own rows into it,
 * repairs the result, switches the retained record to it in one write and deletes its former local
 * file. Its former Drive files stay where they are: the winner's database records them as applied,
 * which makes them absorbed files that a verified winner base deletes.
 *
 * A winner this device can never apply (an unreadable or foreign-owner base, one too large, a newer
 * format) must not freeze it: the third such failure in a row is persisted in the loser's sync
 * state ([ConvergenceBlock]), after which the loser goes on publishing to its own files and every
 * later run is only a retry. A failure of the network, Drive or the local database says nothing
 * about the winner and neither counts nor resets that streak.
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
    erasedElsewhere: ErasedElsewhereSink = ErasedElsewhereSink.None,
) {
  private val streak = FailureStreak(telemetry, failures)
  private val erasedLoser = ErasedLoserReport(telemetry, erasedElsewhere)

  /**
   * The winner whose files a run stopped on because they need a newer app; it stands until a run
   * builds or reads other permanent news about them, or until a listing shows that its files are
   * gone or changed ([listed]). In memory only: the trigger tries the convergence again once per
   * foreground or Back up now, so a new process learns it again then, and an app update (a new
   * process) is what ends it.
   */
  val newerAppWinner: StateFlow<DatasetId?>
    field = MutableStateFlow<DatasetId?>(null)

  // Written before [newerAppWinner], so a reader that sees the winner sees the files it stands on.
  private val newerAppFiles = MutableStateFlow<Set<String>>(emptySet())

  /**
   * Ends the newer-app finding when [files], the listing a cycle took anyway, no longer show the
   * files it was made from: a different base or change can be readable, and an erased or replaced
   * winner has nothing left to wait for. The next request then judges the convergence afresh.
   */
  fun listed(files: List<SyncFile>) {
    val winner = newerAppWinner.value ?: return
    val now = files.idsOf(winner)
    if (now.isEmpty() || now != newerAppFiles.value) newerAppWinner.compareAndSet(winner, null)
  }

  /**
   * Converges the open dataset into [winner], or into a lower one if Drive now shows it; does
   * nothing when the request is stale, which includes an erase marker that names the open dataset:
   * that is reported to the [ErasedElsewhereSink] instead, whose reaction erases it. The result is
   * `null` when the run failed with the failure shown to the person, and `false` when the
   * convergence is held (see [ConvergenceBlock]): the loser is open again and nothing is shown.
   */
  fun converge(winner: DatasetId): Deferred<Boolean?> =
      transitions.runTransition(TransitionKind.Converge) { run(this, winner) }

  @Suppress("TooGenericExceptionCaught")
  private suspend fun run(scope: TransitionScope, requested: DatasetId): Boolean {
    try {
      return perform(scope, requested).also { completed -> if (completed) streak.succeeded() }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      streak.failed(requested, error)
      throw error
    }
  }

  /** `false` when the convergence is held and the loser is open again. */
  private suspend fun perform(scope: TransitionScope, requested: DatasetId): Boolean {
    val plan = if (resumeSwitchFoundErased()) null else revalidate(requested)
    if (plan == null) return true
    var created = false
    scope.onFailure { settleAfterFailure(plan, created) }
    telemetry.breadcrumb(SyncBreadcrumb.Converge)
    datasets.close()
    storage.discardEarlierAttempt(
        plan.winner,
        namedByRecord = retained.state.first().orThrow().names(plan.winner.id),
    )
    reached(ConvergeStep.Closed)
    created = true
    val build = buildOrHold(plan, requested)
    if (build == Build.Built) {
      reached(ConvergeStep.Ready)
      retained.convergeTo(from = plan.loser, to = plan.winner).orThrow()
      reached(ConvergeStep.Switched)
      finishSwitch(plan.loser.id, plan.winner)
      reached(ConvergeStep.Opened)
    }
    return build != Build.Held
  }

  /**
   * Builds the winner's database. A failure that leaves the convergence held is not thrown: the
   * partial winner file is deleted and the loser reopened, as a failed transition would, but
   * without a blocking error, because the person can keep using the loser. A marker that names the
   * loser ends the build as [Build.Erased]: the winner's file is deleted and the sink is told
   * before the loser is reopened, so the gate it holds keeps the erased dataset closed.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun buildOrHold(plan: Convergence, requested: DatasetId): Build =
      try {
        storage.withDatabase(plan.winner) { build(plan, it) }
        newerAppWinner.value = null
        Build.Built
      } catch (error: CancellationException) {
        throw error
      } catch (error: ConvergenceFailure.LoserErased) {
        erasedLoser.reported(plan.loser, former = null, error.erasure)
        settleAfterFailure(plan, created = true)
        Build.Erased
      } catch (_: PrivateApplyFailure.UpdateRequired) {
        storage.holdConvergence(plan)
        newerAppFiles.value = plan.winnerFiles
        newerAppWinner.value = plan.winner.id
        settleAfterFailure(plan, created = true)
        Build.Held
      } catch (error: Exception) {
        // A failure of the network or Drive says nothing about the files, so what an earlier run
        // learned about them stands.
        if ((error as? PrivateApplyFailure)?.isPermanent == true) newerAppWinner.value = null
        if (!storage.recordBlock(plan, error)) throw error
        streak.failed(requested, error)
        settleAfterFailure(plan, created = true)
        Build.Held
      }

  /**
   * A record that still names a former dataset was switched by a convergence that failed before its
   * local file was deleted: finish that first, then judge the request against what is open. `true`
   * when instead a marker names the record's dataset or that former one: the former's rows are in
   * the dataset, so the sink is told while the record still carries `convergedFrom` (the reaction
   * needs it) and the switch is left for the reaction, which deletes both files.
   */
  private suspend fun resumeSwitchFoundErased(): Boolean {
    // Only the open account's own record: with the guest open, any other account's would open.
    val open = (datasets.active.value as? ActiveDataset.Open)?.session?.dataset as? Dataset.Google
    val record = open?.let { retained.state.first().orThrow().recordOf(it.subject) }
    val formerId = record?.convergedFrom
    if (record == null || formerId == null) return false
    // Without a listing the switch finishes as before: the revalidation that follows needs one too.
    val erasure = driveFor(record.dataset).listingOrNull()?.erasure
    val erased = erasedLoser.reported(record.dataset, formerId, erasure)
    if (!erased) {
      // Opening a file that is gone would create a new, empty dataset under the retained ID.
      if (!storage.exists(record.dataset)) {
        throw DataError.RetainedDatasetFileMissing(record.dataset)
      }
      datasets.ensureOpenOrThrow(record.dataset)
      finishSwitch(formerId, record.dataset)
    }
    return erased
  }

  /**
   * The convergence the open dataset needs now, `null` for a stale request: the open session must
   * be the retained Google dataset, the request lower than it, no marker of a fresh listing may
   * name it, and that listing must still show a lower dataset, whose lowest ID wins whatever was
   * requested. A marker that names the loser is not a convergence however low the winner is: the
   * hidden listing would still answer `ConvergeTo` and carry the erased rows over.
   */
  private suspend fun revalidate(requested: DatasetId): Convergence? {
    val session = (datasets.active.value as? ActiveDataset.Open)?.session
    val loser =
        (session?.dataset as? Dataset.Google)?.takeIf {
          requested < it.id && retained.record(it.subject).first().orThrow()?.dataset == it
        }
    if (session == null || loser == null) return null
    val listing = driveFor(loser).listOrThrow()
    return listing
        .takeUnless { erasedLoser.reported(loser, former = null, it.erasure) }
        ?.let { lowerDataset(it, loser, storage.of(session.scope.get<TallybookDatabase>())) }
        ?.let { Convergence(loser, Dataset.Google(it, loser.subject), listing.files.idsOf(it)) }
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
    driveFor(plan.winner).requireNotErased(plan.loser)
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
    val record =
        (retained.record(plan.loser.subject).first() as? DataOutcome.Success)?.data ?: return
    if (record.dataset == plan.winner) {
      datasets.ensureOpen(plan.winner)
    } else {
      if (created) storage.delete(plan.winner)
      datasets.ensureOpen(plan.loser)
    }
  }

  private suspend fun reached(step: ConvergeStep) = checkpoints.reached(step.checkpoint)
}

private class FailureStreak(
    private val telemetry: SyncTelemetry,
    private val failures: DataFailureReporter,
) {
  // Touched only under the transition lock, so one run at a time.
  private var winner: DatasetId? = null
  private var count = 0

  fun succeeded() {
    winner = null
    count = 0
  }

  /**
   * Reports the failure and counts it against the same winner as the one before; the third raises
   * the event once.
   */
  fun failed(requested: DatasetId, error: Exception) {
    failures.onFailure(DataOperation.DATASET_CONVERGE, error)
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

/** The lower dataset [listing] shows, which ignores a hold: a retry must see it. */
private suspend fun lowerDataset(
    listing: Listing,
    loser: Dataset.Google,
    db: AssociationDb,
): DatasetId? {
  val decision = analyze(db.state.readTransaction { listingInput(listing.files, loser.id) })
  return (decision as? ListingDecision.ConvergeTo)?.winner
}

/**
 * The last check before the record switches, on a listing taken now: the build took as long as the
 * winner's files needed, and a marker that appeared meanwhile must not have the [loser]'s rows
 * carried over. A marker after this listing is the publish race of the erase's design.
 */
private suspend fun OwnerDrive.requireNotErased(loser: Dataset.Google) {
  val erasure = listOrThrow().erasure
  if (erasure.names(loser.id)) throw ConvergenceFailure.LoserErased(erasure)
}

/** `null` when the listing cannot be read; the caller decides whether that matters. */
private suspend fun OwnerDrive.listingOrNull(): Listing? =
    try {
      listOrThrow()
    } catch (_: PrivateApplyFailure.ListingFailed) {
      null
    }

/**
 * Holds the convergence into the winner at once: files that need a newer app are not applied by any
 * number of retries, so waiting for the streak to reach the hold would only show the person a
 * failure with a Retry that cannot succeed.
 */
private suspend fun AssociationStorage.holdConvergence(plan: Convergence) {
  withDatabase(plan.loser) { loser ->
    do {
      val block = loser.state.recordConvergenceBlock(plan.winner.id)
    } while (!block.isHeld)
  }
}

/**
 * Counts [error] against the winner in the closed loser's sync state when it is permanent, and says
 * whether the convergence is held afterwards. Any other failure leaves the streak as it was.
 */
private suspend fun AssociationStorage.recordBlock(plan: Convergence, error: Exception): Boolean =
    withDatabase(plan.loser) { loser ->
      if ((error as? PrivateApplyFailure)?.isPermanent == true) {
        loser.state.recordConvergenceBlock(plan.winner.id).isHeld
      } else {
        loser.state.read()?.convergenceBlock?.let { it.winner == plan.winner.id && it.isHeld } ==
            true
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
 * that the open session is the loser, that the loser's record names it and that a fresh listing
 * gives `ConvergeTo(winner)` with a winner lower than the loser. Even then the file is deleted only
 * if no record of any account names it ([namedByRecord]: it would be that account's data), it is
 * readable, owned by the same subject, and has no verified base and nothing staged; otherwise
 * nothing is touched and the run fails.
 */
private suspend fun AssociationStorage.discardEarlierAttempt(
    winner: Dataset.Google,
    namedByRecord: Boolean,
) {
  if (!exists(winner)) return
  val state = if (namedByRecord) null else readSyncState(winner)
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
