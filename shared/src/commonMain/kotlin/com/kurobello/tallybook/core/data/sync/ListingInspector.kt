package com.kurobello.tallybook.core.data.sync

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
import com.kurobello.tallybook.core.model.sync.planCompaction
import com.kurobello.tallybook.core.model.sync.unappliedForeignDatasets
import com.kurobello.tallybook.core.model.sync.withoutDeclined

private const val MISSING_CONFIRMATIONS = 2

private const val NOT_YET_MERGEABLE = "NotYetMergeable"
private const val OTHER_DATASET = "OtherDataset"

/** Files this decision still asks to apply; stage 2 stops on any of them. */
private fun ListingDecision.toApply(): List<SyncFile.Recognized> =
    when (this) {
      is ListingDecision.Ready -> toApply
      is ListingDecision.NeedsFirstBase -> toApply
      else -> emptyList()
    }

/**
 * Stage 2 stopped on any file of another dataset, not only a lower one, and on any file left to
 * apply; the cycle cannot apply or converge yet, so a decision that lets either through stops here.
 */
private fun stageTwoStop(input: ListingInput, decision: ListingDecision): String? =
    when {
      input.withoutDeclined().unappliedForeignDatasets().isNotEmpty() -> OTHER_DATASET
      decision.toApply().isNotEmpty() -> NOT_YET_MERGEABLE
      else -> null
    }

/** A listing and what it allows: the decision is [ListingDecision.NeedsFirstBase] or `Ready`. */
internal class Analysis(val listing: Listing, val decision: ListingDecision)

/**
 * Reads one listing against this database's bookkeeping and turns every decision that stops the
 * dataset into a persisted pause and a status. Until the cycle applies files and converges, files
 * to apply and a lower dataset keep stage 2's pause.
 */
internal class ListingInspector(private val drive: OwnerDrive, private val context: CycleContext) {
  private val stateStore = context.stateStore

  suspend fun inspect(listed: Listing): Step<Analysis> {
    context.step = SyncStep.ANALYZE
    var listing = listed
    var decision = decide(listing)
    if (decision.toApply().isNotEmpty()) {
      when (val live = withoutVanished(listing, decision.toApply())) {
        is Step.Stop -> return live
        is Step.Ok -> {
          listing = live.value
          decision = decide(listing)
        }
      }
    }
    return when (decision) {
      is ListingDecision.UpdateRequired -> Step.Stop(updateRequired(decision, listing.files))
      is ListingDecision.ChoiceRequired -> {
        context.pause(SyncPause.ChoiceRequired, decision.reason.name)
        Step.Stop(SyncStatus.ChoiceRequired)
      }
      is ListingDecision.ConfirmBasesMissing -> Step.Stop(confirmBasesMissing(decision.baseIds))
      is ListingDecision.ConvergeTo -> {
        context.pause(SyncPause.ChoiceRequired, OTHER_DATASET)
        Step.Stop(SyncStatus.ChoiceRequired)
      }
      is ListingDecision.NeedsFirstBase,
      is ListingDecision.Ready -> {
        val stop = stageTwoStop(input(listing), decision)
        if (stop == null) {
          rememberListing(decision)
          Step.Ok(Analysis(listing, decision))
        } else {
          context.pause(SyncPause.ChoiceRequired, stop)
          Step.Stop(SyncStatus.ChoiceRequired)
        }
      }
    }
  }

  /** The decision alone, with no pause, write or event: for a listing the cycle took itself. */
  suspend fun decide(listing: Listing): ListingDecision = analyze(input(listing))

  private suspend fun input(listing: Listing): ListingInput = stateStore.readTransaction {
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
    )
  }

  /**
   * [listing] without the files it still shows although Drive no longer has them, when no file the
   * decision waits on is left: a corrupt upload this device deleted, or one another device did, can
   * linger in a listing. Each unapplied file is asked for by ID, stopping at the first that
   * answers, and the listing is returned as it is then.
   */
  private suspend fun withoutVanished(
      listing: Listing,
      toApply: List<SyncFile.Recognized>,
  ): Step<Listing> {
    val unapplied = toApply.map { it.fileId }
    val vanished = mutableSetOf<String>()
    var stopped: Step<Listing>? = null
    for (id in unapplied) {
      if (stopped != null) break
      when (val probe = context.settle(drive.call { metadata(it, id) })) {
        is Step.Stop -> stopped = probe
        is Step.Ok -> if (probe.value == null) vanished += id else stopped = Step.Ok(listing)
      }
    }
    return stopped
        ?: Step.Ok(Listing(listing.files.filterNot { it.fileId in vanished }, listing.serverTime))
  }

  /** The compaction plan [listing] allows, `null` when it does not allow one. */
  suspend fun compactionPlan(listing: Listing): CompactionPlan? =
      (decide(listing) as? ListingDecision.Ready)?.let {
        val outboxEmpty = stateStore.readTransaction { outboxSize() } == 0
        planCompaction(it, outboxEmpty = outboxEmpty, onStop = false)
      }

  private suspend fun updateRequired(
      decision: ListingDecision.UpdateRequired,
      files: List<SyncFile>,
  ): SyncStatus {
    context.pause(SyncPause.UpdateRequired)
    val newest =
        files
            .filterIsInstance<SyncFile.Recognized>()
            .filter { it.fileId in decision.fileIds }
            .maxOfOrNull { it.formatVersion }
    context.telemetry.event(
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
