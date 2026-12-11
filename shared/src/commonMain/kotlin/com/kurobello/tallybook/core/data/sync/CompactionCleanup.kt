package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult

private const val CLEANUP_UNVERIFIED = "cleanup_unverified"

/** What a cleanup needs to prove its deletes, read in one transaction. */
private class CleanupSnapshot(
    val verifiedBase: String?,
    val manifest: Set<String>,
    val ids: Set<String>,
)

/**
 * The only code that deletes Drive files other than a staged upload. It deletes exactly the IDs of
 * `sync_cleanup`, which an acknowledged base installs from its own manifest, and only while that
 * base is still the verified one and Drive still holds it with the manifest this database recorded.
 * Anything else abandons the set: leaving a file is always safe, because the next compaction folds
 * it into its own manifest and deletes it only once that base is verified. The one normal way for
 * the verified base to be gone, another device's base replacing it, drops the set without an error.
 */
internal class CompactionCleanup(
    private val drive: OwnerDrive,
    private val inspector: ListingInspector,
    private val context: CycleContext,
) {
  private val stateStore = context.stateStore

  suspend fun cleanUp(): Step<Unit> {
    context.step = SyncStep.CLEANUP
    val snapshot = stateStore.readTransaction {
      val verified = current()?.verifiedBaseFileId
      CleanupSnapshot(verified, verified?.let(::baseManifest).orEmpty(), cleanupIds())
    }
    if (snapshot.ids.isEmpty()) return Proceed
    val verified = snapshot.verifiedBase
    val provable =
        verified != null && verified !in snapshot.ids && snapshot.manifest.containsAll(snapshot.ids)
    return if (provable) {
      context.settle(drive.call { metadata(it, verified) }).andThen { file ->
        when {
          file.holds(verified, snapshot.manifest) -> deleteAll(snapshot.ids)
          file == null ->
              isSuperseded(verified).andThen { superseded ->
                if (superseded) dropSuperseded(snapshot) else abandon(snapshot)
              }
          else -> abandon(snapshot)
        }
      }
    } else {
      abandon(snapshot)
    }
  }

  private fun SyncFile?.holds(baseId: String, manifest: Set<String>): Boolean =
      this is SyncFile.Recognized &&
          fileId == baseId &&
          kind == SyncFileKind.Base &&
          datasetId == drive.owner.id &&
          manifestSha256 == manifestDigest(manifest.toList())

  /**
   * Another device's compaction deletes the bases its own base supersedes, ours included, so a
   * verified base that is gone while a listed base of the dataset names it (in `supersedes`, or in
   * the manifest this database recorded when it applied that base) was replaced, not lost. A
   * listing that cannot be read, or a base nothing names, is not that.
   */
  private suspend fun isSuperseded(baseId: String): Step<Boolean> =
      context.listingOrNull(drive).map { listing ->
        listing != null && isSupersededIn(listing, baseId)
      }

  private suspend fun isSupersededIn(listing: Listing, baseId: String): Boolean {
    val ready = inspector.decide(listing) as? ListingDecision.Ready ?: return false
    val live = ready.datasetFiles.toSet()
    val bases =
        listing.files.filterIsInstance<SyncFile.Recognized>().filter {
          it.kind == SyncFileKind.Base && it.fileId in live
        }
    val known = stateStore.readTransaction {
      bases.associate { it.fileId to baseManifest(it.fileId) }
    }
    return bases.any { baseId in it.supersedes || baseId in known.getValue(it.fileId) }
  }

  private suspend fun dropSuperseded(snapshot: CleanupSnapshot): Step<Unit> {
    snapshot.ids.forEach { stateStore.removeCleanup(it) }
    context.telemetry.breadcrumb(SyncBreadcrumb.CleanupSuperseded)
    return Proceed
  }

  private suspend fun abandon(snapshot: CleanupSnapshot): Step<Unit> {
    context.telemetry.event(
        SyncReport(
            SyncEventKey.COMPACTION_ABORTED,
            reason = SyncReasonCode.VERIFY_FAILED,
            step = SyncStep.CLEANUP,
            counts = mapOf(SyncCountKey.PENDING to snapshot.ids.size),
        )
    )
    snapshot.ids.forEach { stateStore.removeCleanup(it) }
    return Step.Stop(SyncStatus.Failed(CLEANUP_UNVERIFIED, retryable = true))
  }

  /** A kill after a delete and before its row is removed leaves a 404 for the next cycle. */
  private suspend fun deleteAll(ids: Set<String>): Step<Unit> {
    var deleted = 0
    for (id in ids.sorted()) {
      val call = drive.call { delete(it, id) }
      val step = if (call.confirmsDeletion()) Proceed else context.settle(call)
      if (step is Step.Stop) {
        report(deleted, ids.size - deleted)
        return step
      }
      context.checkpoints.reached(SyncCheckpoint.AfterCleanupDelete)
      stateStore.removeCleanup(id)
      deleted++
    }
    report(deleted, 0)
    return Proceed
  }

  private fun report(deleted: Int, pending: Int) =
      context.telemetry.breadcrumb(SyncBreadcrumb.Cleanup(deleted, pending))
}

private fun DriveCall<Unit>.confirmsDeletion(): Boolean =
    this is DriveCall.Completed &&
        when (val outcome = result) {
          is GoogleApiResult.Success -> true
          is GoogleApiResult.Failure -> outcome.error == GoogleApiError.NotFound
        }
