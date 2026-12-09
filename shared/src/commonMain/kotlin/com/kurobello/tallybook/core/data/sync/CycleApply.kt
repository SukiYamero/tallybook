package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import kotlin.time.Duration
import kotlinx.coroutines.delay

/**
 * The listings taken before a file an apply waits on is checked by ID: two re-lists, then probe.
 */
private const val MAX_ROUNDS = 3

/** The files this decision still asks to apply; only a dataset with files to read has any. */
internal fun ListingDecision.unapplied(): List<SyncFile.Recognized> =
    when (this) {
      is ListingDecision.Ready -> toApply
      is ListingDecision.NeedsFirstBase -> toApply
      else -> emptyList()
    }

private fun Listing.kinds(): Map<String, SyncFileKind> =
    files.filterIsInstance<SyncFile.Recognized>().associate { it.fileId to it.kind }

/**
 * Step 4 of the cycle: applies the dataset's unapplied files so that publication and compaction
 * decide on top of what this database holds. It owns the loop around [SyncApplier], which knows
 * nothing about listings or statuses: a file the listing shows but Drive answers 404 for sends the
 * cycle back to list again after a short delay, and one that is still missing by ID at the third
 * look is a listing ghost, left out of this cycle.
 *
 * Without Google's time no stamp bound exists, so nothing is applied and the cycle goes on; the
 * publisher then declines a first base while files are unapplied. A file that stays unapplied after
 * the rounds ends the cycle as [SyncStatus.Pending], for the next trigger to retry.
 */
internal class CycleApply(
    private val drive: OwnerDrive,
    private val applier: SyncApplier,
    private val inspector: ListingInspector,
    private val context: CycleContext,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
) {
  /** The analysis to publish against: the given one, or that of the listing after the apply. */
  suspend fun apply(first: Analysis): Step<Analysis> {
    var step: Step<Analysis> = Step.Ok(first)
    // One round more than the listings: the one that follows the ghosts' removal.
    for (round in 0..MAX_ROUNDS) {
      val analysis = (step as? Step.Ok)?.value?.takeIf { it.hasWork() } ?: break
      step = attempt(analysis, round)
    }
    return step.andThen { if (it.hasWork()) Step.Stop(SyncStatus.Pending) else step }
  }

  private fun Analysis.hasWork(): Boolean =
      decision.unapplied().isNotEmpty() && listing.serverTime != null

  private suspend fun attempt(analysis: Analysis, round: Int): Step<Analysis> {
    context.step = SyncStep.APPLY
    val toApply = analysis.decision.unapplied()
    val serverTime = checkNotNull(analysis.listing.serverTime)
    return when (val result = applier.apply(toApply, serverTime, analysis.listing.kinds())) {
      is ApplyResult.Applied,
      ApplyResult.NothingToApply -> inspector.inspect(analysis.listing)
      ApplyResult.Relist -> afterRelist(analysis, toApply, round)
      is ApplyResult.Paused -> paused(result)
      is ApplyResult.DriveFailure -> driveFailed(result.call)
      ApplyResult.LocalFailure -> Step.Stop(SyncStatus.Failed("local_storage", retryable = true))
    }
  }

  /** The first two missing files list again; the third asks by ID; a fourth is left for later. */
  private suspend fun afterRelist(
      analysis: Analysis,
      toApply: List<SyncFile.Recognized>,
      round: Int,
  ): Step<Analysis> =
      when {
        round < MAX_ROUNDS - 1 -> relist()
        round == MAX_ROUNDS - 1 -> withoutVanished(analysis, toApply)
        else -> Step.Stop(SyncStatus.Pending)
      }

  private suspend fun paused(result: ApplyResult.Paused): Step<Analysis> {
    context.pause(result.pause, result.detail)
    return Step.Stop(result.pause.toStatus())
  }

  private suspend fun driveFailed(call: DriveCall<*>): Step<Analysis> =
      when (val settled = context.settle(call)) {
        is Step.Stop -> settled
        is Step.Ok -> Step.Stop(SyncStatus.Failed("invalid_response", retryable = true))
      }

  private suspend fun relist(): Step<Analysis> {
    pause(RELIST_DELAY)
    context.step = SyncStep.LIST
    return context.settle(drive.call { list(it) }).andThen { inspector.inspect(it) }
  }

  /**
   * Asks Drive for each unapplied file by ID and drops from the listing those it answers 404 for (a
   * corrupt upload this device deleted, or one another device did, can linger in a listing). With
   * none to drop, the listing is right and the file really is unreadable for now.
   */
  private suspend fun withoutVanished(
      analysis: Analysis,
      toApply: List<SyncFile.Recognized>,
  ): Step<Analysis> {
    val vanished = mutableSetOf<String>()
    for (file in toApply) {
      when (val probe = context.settle(drive.call { metadata(it, file.fileId) })) {
        is Step.Stop -> return probe
        is Step.Ok -> if (probe.value == null) vanished += file.fileId
      }
    }
    val listing = analysis.listing
    return if (vanished.isEmpty()) {
      Step.Stop(SyncStatus.Pending)
    } else {
      inspector.inspect(
          Listing(listing.files.filterNot { it.fileId in vanished }, listing.serverTime)
      )
    }
  }
}
