package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/** How long a listing that may lag behind Drive is given before the second look. */
internal val RELIST_DELAY = 2.seconds

/** What the compaction found before it started. */
private class Preconditions(val blocked: Boolean, val cleanup: Int, val outbox: Int)

/** The manifest never names a file the fresh listing does not show. */
private fun CompactionPlan.isListedIn(listing: Listing): Boolean =
    listing.files.mapTo(HashSet()) { it.fileId }.containsAll(manifest)

/**
 * Replaces the files of a dataset with one verified base and then deletes what that base provably
 * contains. A compaction folds Drive's own bytes, requires the result to equal the local content
 * (the only check that sees real data), and uploads it through the publisher's stage, create,
 * verify and acknowledge path with its plan persisted, so a kill at any step resumes or abandons
 * without losing a file. Deletion belongs to [CompactionCleanup].
 *
 * A status of [SyncStatus.UpToDate] means the compaction did what it could and the cycle goes on;
 * an aborted compaction that left nothing wrong (a file another device already removed, an edit
 * that arrived) is one.
 */
internal class SyncCompactor(
    private val drive: OwnerDrive,
    private val inspector: ListingInspector,
    private val fold: CompactionFold,
    private val upload: CompactionUpload,
    private val context: CycleContext,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
) : CompactionHook {
  private val cleanup = CompactionCleanup(drive, inspector, context)

  override suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus = cleanup.cleanUp().asStatus()

  /**
   * [plan] comes from a listing the cycle took right before; this takes its own to learn each
   * file's digest, and a second one only to retry after a hash mismatch.
   */
  override suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus =
      preconditions()
          .andThen { requireApplied(plan) }
          .andThen { list() }
          .andThen { listing ->
            if (plan.isListedIn(listing)) {
              context.telemetry.breadcrumb(SyncBreadcrumb.CompactionStart(plan.manifest.size))
              resolve(plan, fold.attempt(plan, listing)) { retry() }
            } else {
              context.abortCompaction(SyncReasonCode.DOWNLOAD_MISSING)
            }
          }
          .andThen { cleanup.cleanUp() }
          .asStatus()

  /**
   * No file is downloaded for a manifest that names a file this database has not applied: such a
   * base would claim content it does not hold. The refusal costs no Drive request.
   */
  private suspend fun requireApplied(plan: CompactionPlan): Step<Unit> {
    val applied = context.stateStore.readTransaction { appliedFiles().keys }
    return if (applied.containsAll(plan.manifest)) {
      Proceed
    } else {
      context.abortCompaction(SyncReasonCode.UNKNOWN)
    }
  }

  private suspend fun preconditions(): Step<Unit> {
    context.step = SyncStep.COMPACT
    val found =
        context.stateStore.readTransaction {
          val state = current()
          Preconditions(
              blocked = state == null || state.pause != null || state.staged != null,
              cleanup = cleanupIds().size,
              outbox = outboxSize(),
          )
        }
    return when {
      found.blocked || found.cleanup > 0 -> Step.Stop(upToDate())
      found.outbox > 0 -> context.abortCompaction(SyncReasonCode.OUTBOX_CHANGED)
      else -> Proceed
    }
  }

  /** One more look after the delay; a second mismatch is the pause and the event. */
  private suspend fun retry(): Step<Unit> {
    pause(RELIST_DELAY)
    return list().andThen { listing ->
      val plan = inspector.compactionPlan(listing)
      if (plan == null) {
        Step.Stop(upToDate())
      } else {
        requireApplied(plan).andThen {
          resolve(plan, fold.attempt(plan, listing)) { mismatch(plan) }
        }
      }
    }
  }

  private suspend fun resolve(
      plan: CompactionPlan,
      attempt: Attempt,
      onMismatch: suspend () -> Step<Unit>,
  ): Step<Unit> =
      when (attempt) {
        is Attempt.Verified -> upload.upload(plan, attempt.aggregates, attempt.hash)
        is Attempt.Stopped -> Step.Stop(attempt.status)
        Attempt.Mismatch -> onMismatch()
      }

  private suspend fun mismatch(plan: CompactionPlan): Step<Unit> {
    context.pause(SyncPause.CouldNotVerify)
    context.telemetry.event(
        SyncReport(
            SyncEventKey.HASH_MISMATCH,
            step = SyncStep.COMPACT,
            counts = mapOf(SyncCountKey.FILES to plan.download.size),
        )
    )
    return Step.Stop(SyncStatus.CouldNotVerify)
  }

  private suspend fun list(): Step<Listing> = context.settle(drive.call { list(it) })

  private fun upToDate(): SyncStatus.UpToDate = SyncStatus.UpToDate(context.clock.now())

  private fun Step<Unit>.asStatus(): SyncStatus =
      when (this) {
        is Step.Ok -> upToDate()
        is Step.Stop -> status
      }
}
