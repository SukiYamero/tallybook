package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import kotlin.time.Instant

private const val SUFFIX_LENGTH = 4

internal enum class InspectedKind(val label: String) {
  Base("base"),
  Change("change"),
  UnreadableBase("unreadable base"),
  UnreadableChange("unreadable change"),
  Unreadable("unreadable"),
  Unrecognized("unrecognized"),
}

internal enum class InspectedOwner(val label: String) {
  Own("own"),
  Other("other"),
  Unknown("unknown dataset"),
}

internal enum class InspectedRole(val label: String) {
  Current("current"),
  Protection("protection"),
  Plain("-"),
}

internal enum class InspectedState(val label: String) {
  Applied("applied"),
  Quarantined("quarantined"),
  Pending("not applied"),
}

/** One listed file; [idSuffix] is the last four characters of its Drive ID and nothing more. */
internal data class InspectedFile(
    val kind: InspectedKind,
    val owner: InspectedOwner,
    val role: InspectedRole,
    val state: InspectedState,
    val bytes: Long?,
    val idSuffix: String,
)

/** [decision] is the analysis outcome as a stable code; the counts are those of a ready listing. */
internal data class DriveInspection(
    val files: List<InspectedFile>,
    val decision: String,
    val toApply: Int,
    val uncoveredChanges: Int,
)

/** What a read of Drive came to: an inspection, or the status code of the call that failed. */
internal sealed interface DriveReading {
  data class Inspected(val inspection: DriveInspection) : DriveReading

  data class Failed(val outcome: String) : DriveReading

  data object NoSyncState : DriveReading
}

/** The dataset's sync bookkeeping as the tools show it: counts, a phase, and a four-char suffix. */
internal data class LocalSyncSnapshot(
    val outbox: Int,
    val verifiedBaseSuffix: String?,
    val stagedKind: SyncFileKind?,
    val pause: SyncPause?,
    val compactionPhase: CompactionPhase,
    val lastPublishAt: Instant?,
    val appliedFiles: Int,
    val quarantinedFiles: Int,
    val cleanupPending: Int,
)

internal fun inspectListing(
    listing: Listing,
    owner: DatasetId,
    decision: ListingDecision,
    applied: Set<String>,
    quarantined: Set<String>,
): DriveInspection {
  val ready = decision as? ListingDecision.Ready
  val current = ready?.currentBases.orEmpty().toSet()
  val protection = ready?.protectionBases.orEmpty().toSet()
  val files =
      listing.files
          .map { file ->
            InspectedFile(
                kind = file.inspectedKind(),
                owner = file.inspectedOwner(owner),
                role =
                    when (file.fileId) {
                      in current -> InspectedRole.Current
                      in protection -> InspectedRole.Protection
                      else -> InspectedRole.Plain
                    },
                state =
                    when (file.fileId) {
                      in quarantined -> InspectedState.Quarantined
                      in applied -> InspectedState.Applied
                      else -> InspectedState.Pending
                    },
                bytes = (file as? SyncFile.Recognized)?.size,
                idSuffix = file.fileId.takeLast(SUFFIX_LENGTH),
            )
          }
          .sortedWith(compareBy({ it.kind }, { it.idSuffix }))
  return DriveInspection(
      files = files,
      decision = decision.code(),
      toApply = ready?.toApply?.size ?: 0,
      uncoveredChanges = ready?.uncoveredChanges?.size ?: 0,
  )
}

private fun SyncFile.inspectedKind(): InspectedKind =
    when (this) {
      is SyncFile.Recognized ->
          if (kind == SyncFileKind.Base) InspectedKind.Base else InspectedKind.Change
      is SyncFile.Unrecognized -> InspectedKind.Unrecognized
      is SyncFile.Unreadable ->
          when (kind) {
            SyncFileKind.Base -> InspectedKind.UnreadableBase
            SyncFileKind.Change -> InspectedKind.UnreadableChange
            null -> InspectedKind.Unreadable
          }
    }

private fun SyncFile.inspectedOwner(owner: DatasetId): InspectedOwner =
    when {
      this !is SyncFile.Recognized -> InspectedOwner.Unknown
      datasetId == owner -> InspectedOwner.Own
      else -> InspectedOwner.Other
    }

private fun ListingDecision.code(): String =
    when (this) {
      is ListingDecision.UpdateRequired -> "update_required"
      is ListingDecision.ConvergeTo -> "converge_to"
      is ListingDecision.ChoiceRequired -> "choice_required"
      is ListingDecision.ConfirmBasesMissing -> "confirm_bases_missing"
      is ListingDecision.NeedsFirstBase -> "needs_first_base"
      is ListingDecision.Ready -> "ready"
    }
