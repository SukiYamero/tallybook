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
import com.kurobello.tallybook.core.model.sync.planCompaction

/** Step 8 of the cycle: cleanup of an earlier compaction, then a compaction when one is due. */
internal class CycleMaintenance(
    private val drive: OwnerDrive,
    private val inspector: ListingInspector,
    private val context: CycleContext,
) {
  private val stateStore = context.stateStore

  /** [uploaded] is the size of the file this cycle published, `null` when it published nothing. */
  suspend fun maintain(analysis: Analysis, uploaded: Long?): Step<Unit> =
      when (val granted = drive.grant()) {
        is GoogleAccessResult.Failure -> Step.Stop(granted.error.toStatus())
        is GoogleAccessResult.Success -> {
          val grant = granted.value
          cleanUp(grant).andThen { compact(grant, analysis, uploaded) }
        }
      }

  private suspend fun cleanUp(grant: DriveAccessGrant): Step<Unit> =
      if (stateStore.readTransaction { cleanupIds() }.isEmpty()) {
        Proceed
      } else {
        context.step = SyncStep.CLEANUP
        context.compaction.cleanUp(grant).asStep()
      }

  private suspend fun compact(
      grant: DriveAccessGrant,
      analysis: Analysis,
      uploaded: Long?,
  ): Step<Unit> =
      plan(analysis, uploaded)?.let { plan ->
        context.step = SyncStep.COMPACT
        context.compaction.compact(grant, plan).asStep()
      } ?: Proceed

  /**
   * A listing taken before the upload decides whether compaction can be due: the upload adds one
   * uncovered change of [uploaded] bytes. Only then is the listing read again, so a normal cycle
   * stays at list, generateIds and create.
   */
  private suspend fun plan(analysis: Analysis, uploaded: Long?): CompactionPlan? {
    val ready = analysis.decision as? ListingDecision.Ready
    val grown =
        ready
            ?.takeIf { uploaded != null }
            ?.let {
              it.copy(
                  uncoveredChanges = it.uncoveredChanges + uploadedChange(checkNotNull(uploaded))
              )
            } ?: ready
    val due = grown?.let { compactionDue(it, baseBytes(it, analysis.listing)) }
    return if (due == true && stateStore.read()?.pause == null) {
      planFrom(if (uploaded == null) analysis.listing else relist())
    } else {
      null
    }
  }

  private suspend fun planFrom(listing: Listing?): CompactionPlan? = listing?.let { fresh ->
    (inspector.decide(fresh) as? ListingDecision.Ready)?.let {
      val outboxEmpty = stateStore.readTransaction { outboxSize() } == 0
      planCompaction(it, outboxEmpty = outboxEmpty, onStop = false)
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

  /** A failed re-list only skips compaction: the upload already succeeded. */
  private suspend fun relist(): Listing? =
      when (val step = context.settle(drive.call { list(it) })) {
        is Step.Ok -> step.value
        is Step.Stop -> null
      }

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
