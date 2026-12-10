package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep

private val UPLOAD_REJECTED = setOf(UPLOAD_MISMATCH, UPLOAD_MISSING)

/**
 * Encodes the folded content as the new base and takes it through the publisher's stage, create,
 * verify and acknowledge path, with the plan persisted so a crash after the upload can still
 * install the cleanup set (or discard the base, deleting nothing).
 */
internal class CompactionUpload(
    private val preparer: PublicationPreparer,
    private val publisher: CyclePublisher,
    private val context: CycleContext,
) {
  suspend fun upload(
      plan: CompactionPlan,
      aggregates: List<SyncAggregate>,
      hash: String,
  ): Step<Unit> {
    val staged =
        stagedPlan(plan, context.stateStore.readTransaction { appliedFiles() })
            ?: return context.abortCompaction(SyncReasonCode.UNKNOWN)
    val info = SyncBaseInfo(plan.manifest.sorted(), plan.supersedes, hash)
    return when (val prepared = preparer.compactedBase(aggregates, info, staged)) {
      is Prepared.NotRestorable -> {
        context.telemetry.event(
            SyncReport(
                SyncEventKey.MERGE_INVARIANT,
                reason = SyncReasonCode.NOT_RESTORABLE,
                step = SyncStep.ENCODE,
            )
        )
        Step.Stop(SyncStatus.Failed("not_restorable:${prepared.reason.code}", retryable = false))
      }
      else -> published(publisher.publishPrepared(prepared))
    }
  }

  private fun published(step: Step<Uploaded?>): Step<Unit> =
      when (step) {
        is Step.Ok -> {
          context.telemetry.breadcrumb(SyncBreadcrumb.CompactionVerified)
          Proceed
        }
        is Step.Stop -> {
          if ((step.status as? SyncStatus.Failed)?.reason in UPLOAD_REJECTED) {
            context.reportAborted(SyncReasonCode.VERIFY_FAILED, SyncStep.VERIFY)
          }
          step
        }
      }

  /**
   * What an acknowledgement will install: `null` unless the plan is coherent, that is every
   * manifest file has a known kind, every superseded base is in the manifest, and no file to delete
   * is a superseded base (the protection base stays until the next base is verified).
   */
  private fun stagedPlan(plan: CompactionPlan, kinds: Map<String, SyncFileKind>): StagedPlan? {
    val manifest = plan.manifest.associateWith { kinds[it] ?: return null }
    val coherent =
        plan.supersedes.all { it in manifest } &&
            plan.cleanup.all { it in manifest && it !in plan.supersedes }
    return StagedPlan(manifest, plan.supersedes.toSet(), plan.cleanup.toSet()).takeIf { coherent }
  }
}
