package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.ListingInput
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.model.sync.heldConvergence
import com.kurobello.tallybook.core.model.sync.planCompaction

private const val MISSING_CONFIRMATIONS = 2

/** A listing and what it allows: the decision is [ListingDecision.NeedsFirstBase] or `Ready`. */
internal class Analysis(val listing: Listing, val decision: ListingDecision)

private suspend fun CycleContext.updateRequired(
    decision: ListingDecision.UpdateRequired,
    files: List<SyncFile>,
): SyncStatus {
  pause(SyncPause.UpdateRequired)
  val newest =
      files
          .filterIsInstance<SyncFile.Recognized>()
          .filter { it.fileId in decision.fileIds }
          .maxOfOrNull { it.formatVersion }
  telemetry.event(
      SyncReport(
          SyncEventKey.NEWER_FORMAT,
          step = SyncStep.ANALYZE,
          counts = mapOf(SyncCountKey.FILES to decision.fileIds.size),
          formatVersion = newest,
      )
  )
  return SyncStatus.UpdateRequired
}

/**
 * Reads one listing against this database's bookkeeping and turns every decision that stops the
 * dataset into a persisted pause and a status. A lower dataset's files are not a pause: they ask
 * [convergence] and end the cycle as [SyncStatus.Converging], leaving the dataset eligible. Once
 * the convergence into that dataset is held (see [ConvergenceBlock]) the cycle goes on with this
 * dataset's own files, never touching the lower dataset's, and [heldStatus] keeps asking.
 */
internal class ListingInspector(
    private val drive: OwnerDrive,
    private val context: CycleContext,
    private val convergence: ConvergenceCheck,
) {
  private val stateStore = context.stateStore

  // A cycle runs alone, so one field is enough; every inspect sets it again.
  private var heldWinner: DatasetId? = null

  suspend fun inspect(listing: Listing): Step<Analysis> {
    context.step = SyncStep.ANALYZE
    convergence.listed(listing.files)
    val input = input(listing)
    heldWinner = input.heldConvergence()
    return when (val decision = analyze(input)) {
      is ListingDecision.UpdateRequired ->
          Step.Stop(context.updateRequired(decision, listing.files))
      is ListingDecision.ChoiceRequired -> {
        context.pause(SyncPause.ChoiceRequired, decision.reason.name)
        Step.Stop(SyncStatus.ChoiceRequired)
      }
      is ListingDecision.ConfirmBasesMissing -> Step.Stop(confirmBasesMissing(decision.baseIds))
      is ListingDecision.ConvergeTo -> {
        convergence.requested(decision.winner)
        Step.Stop(SyncStatus.Converging)
      }
      is ListingDecision.NeedsFirstBase,
      is ListingDecision.Ready -> Step.Ok(Analysis(listing, decision))
    }
  }

  /**
   * What a cycle that completed ends with while a lower dataset's convergence is held: it asks for
   * the convergence again, and an up-to-date dataset is shown as [SyncStatus.ConvergenceBlocked]
   * because its backup is to its own files only, or as [SyncStatus.UpdateRequired] when the lower
   * dataset's files are what an update would let it join. The status asks for the update without
   * pausing: this dataset keeps publishing.
   */
  fun heldStatus(status: SyncStatus): SyncStatus {
    val winner = heldWinner ?: return status
    convergence.requested(winner)
    return when {
      status !is SyncStatus.UpToDate -> status
      convergence.needsNewerApp(winner) -> SyncStatus.UpdateRequired
      else -> SyncStatus.ConvergenceBlocked
    }
  }

  /**
   * Records the bases [analysis] lists as known. It runs after the apply, not with [inspect]: a
   * base that only a lagging listing still shows must not count as one this database has seen.
   */
  suspend fun remember(analysis: Analysis): Step<Analysis> {
    rememberListing(analysis.decision)
    return Step.Ok(analysis)
  }

  /** The decision alone, with no pause, write or event: for a listing the cycle took itself. */
  suspend fun decide(listing: Listing): ListingDecision = analyze(input(listing))

  /** The pure analysis' input for [listing] and this database's bookkeeping. */
  suspend fun input(listing: Listing): ListingInput = stateStore.readTransaction {
    val state = checkNotNull(current()) { "The dataset has no sync state" }
    val applied = appliedFiles()
    ListingInput(
        files = listing.files,
        datasetId = drive.owner.id,
        applied = applied.keys,
        quarantined = quarantined(),
        knownManifests =
            applied.filterValues { it == SyncFileKind.Base }.keys.associateWith(::baseManifest),
        lastKnownBases = state.lastKnownBases.toSet(),
        stagedFileId = state.staged?.fileId,
        maxFormatVersion = SYNC_FILE_FORMAT_VERSION,
        heldWinner = state.convergenceBlock?.takeIf { it.isHeld }?.winner,
    )
  }

  /** The compaction plan [listing] allows, `null` when it does not allow one. */
  suspend fun compactionPlan(listing: Listing): CompactionPlan? =
      (decide(listing) as? ListingDecision.Ready)?.let {
        val outboxEmpty = stateStore.readTransaction { outboxSize() } == 0
        planCompaction(it, outboxEmpty = outboxEmpty, onStop = false)
      }

  /**
   * No base is listed although this database applied some. Only a 404 by ID for every one of them,
   * on two consecutive cycles, means the backups are gone; a file that answers is listing lag.
   */
  private suspend fun confirmBasesMissing(baseIds: Set<String>): SyncStatus {
    var answer: SyncStatus? = null
    for (id in baseIds) {
      if (answer == null) answer = probeBase(id)
    }
    return answer ?: recordMissing()
  }

  /** `null` when the base answers 404; the status to stop with when it exists or the call fails. */
  private suspend fun probeBase(id: String): SyncStatus? =
      when (val probe = context.settle(drive.call { metadata(it, id) })) {
        is Step.Stop -> probe.status
        is Step.Ok -> if (probe.value == null) null else SyncStatus.Pending
      }

  private suspend fun recordMissing(): SyncStatus =
      if (stateStore.missingObserved() >= MISSING_CONFIRMATIONS) {
        context.pause(SyncPause.BackupsMissing)
        SyncStatus.BackupsMissing
      } else {
        SyncStatus.Pending
      }

  private suspend fun rememberListing(decision: ListingDecision) {
    val state = checkNotNull(stateStore.read())
    if (state.missingStreak > 0) stateStore.missingCleared()
    val bases = (decision as? ListingDecision.Ready)?.currentBases.orEmpty()
    if (bases.toSet() != state.lastKnownBases.toSet()) stateStore.recordListing(bases)
  }
}
