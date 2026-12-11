package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.compactionDue

/**
 * Step 8 of the cycle: cleanup of an earlier compaction, then a compaction when one is due. It runs
 * on the analysis the apply step left, so a *dataset file* (a listed file of this dataset, whatever
 * installation wrote it) written by another device is already applied, counted among the uncovered
 * changes unless a known base covers it, and part of the manifest of the base this compaction
 * writes. A *foreign file* that reaches the listing after that analysis is outside the plan: it is
 * not downloaded, superseded or deleted, and the next cycle applies it. One that is in the listing
 * but not yet applied makes the plan `null`, so the cycle that sees it applies it first.
 */
internal class CycleMaintenance(
    private val drive: OwnerDrive,
    private val inspector: ListingInspector,
    private val context: CycleContext,
    private val tuning: CompactionTuning = CompactionTuning.Default,
) {
  private val stateStore = context.stateStore

  /** [uploaded] is what this cycle published, `null` when it published nothing. */
  suspend fun maintain(analysis: Analysis, uploaded: Uploaded?): Step<Unit> =
      when (val granted = drive.grant()) {
        is GoogleAccessResult.Failure -> Step.Stop(granted.error.toStatus())
        is GoogleAccessResult.Success -> {
          val grant = granted.value
          cleanUp(grant).andThen { cleaned ->
            if (cleaned) Proceed else compact(grant, analysis, uploaded)
          }
        }
      }

  /**
   * Whether a cleanup ran. It changes what Drive lists, so the analysis this cycle took no longer
   * describes the dataset: a compaction planned from it could name a file just deleted, which the
   * compactor's listing check refuses as an aborted compaction. The compaction waits for the next
   * cycle, whose listing is fresh; it stays due until then.
   */
  private suspend fun cleanUp(grant: DriveAccessGrant): Step<Boolean> =
      if (stateStore.readTransaction { cleanupIds() }.isEmpty()) {
        Step.Ok(false)
      } else {
        context.step = SyncStep.CLEANUP
        context.compaction.cleanUp(grant).asStep().map { true }
      }

  private suspend fun compact(
      grant: DriveAccessGrant,
      analysis: Analysis,
      uploaded: Uploaded?,
  ): Step<Unit> =
      plan(analysis, uploaded)?.let {
        context.step = SyncStep.COMPACT
        context.compaction.compact(grant, it).asStep()
      } ?: Proceed

  /**
   * The listing taken before the upload decides whether compaction can be due: the upload adds one
   * uncovered change of [Uploaded.size] bytes. The plan itself reads the listing the publisher took
   * right after the upload, so it sees the file just written and costs no request.
   */
  private suspend fun plan(analysis: Analysis, uploaded: Uploaded?): CompactionPlan? {
    val ready = analysis.decision as? ListingDecision.Ready
    val grown =
        if (ready != null && uploaded != null) {
          ready.copy(uncoveredChanges = ready.uncoveredChanges + uploadedChange(uploaded.size))
        } else {
          ready
        }
    val due = grown?.let { compactionDue(it, baseBytes(it, analysis.listing), tuning.thresholds) }
    return if (due == true && stateStore.read()?.pause == null) {
      inspector.compactionPlan(uploaded?.listing ?: analysis.listing)
    } else {
      null
    }
  }

  private fun uploadedChange(size: Long) =
      SyncFile.Recognized(
          fileId = "",
          kind = SyncFileKind.Change,
          datasetId = drive.owner.id,
          node = "",
          formatVersion = SYNC_FILE_FORMAT_VERSION,
          sha256 = "",
          contentHash = null,
          manifestSha256 = null,
          supersedes = emptyList(),
          size = size,
          md5Checksum = null,
          sha256Checksum = null,
      )

  private fun baseBytes(ready: ListingDecision.Ready, listing: Listing): Long {
    val current = ready.currentBases.toSet()
    return listing.files
        .filterIsInstance<SyncFile.Recognized>()
        .filter { it.fileId in current }
        .sumOf { it.size ?: 0L }
  }

  private fun SyncStatus.asStep(): Step<Unit> =
      if (this is SyncStatus.UpToDate) Proceed else Step.Stop(this)
}
