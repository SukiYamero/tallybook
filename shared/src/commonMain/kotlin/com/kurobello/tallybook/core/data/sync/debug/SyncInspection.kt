package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.QuarantineReason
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
  EraseMarker("erase marker"),
  UnreadableMarker("unreadable marker"),
}

/** Whose dataset a file belongs to. */
internal enum class InspectedOwner(val label: String) {
  Own("own dataset"),
  Other("other dataset"),
  Unknown("unknown dataset"),
}

/** Whether the installation that wrote a file is this one. */
internal enum class InspectedNode(val label: String) {
  Own("own node"),
  Foreign("foreign node"),
  Unknown("unknown node"),
}

internal enum class InspectedRole(val label: String) {
  Current("current"),
  Protection("protection"),
  Absorbed("absorbed"),
  Plain("-"),
}

internal enum class InspectedState(val label: String) {
  Applied("applied"),
  Quarantined("quarantined"),
  Declined("declined"),
  Pending("not applied"),
}

/**
 * One listed file; [idSuffix] is the last four characters of its Drive ID and nothing more.
 * [quarantineCode] is the reason code of a [InspectedState.Quarantined] file.
 */
internal data class InspectedFile(
    val kind: InspectedKind,
    val owner: InspectedOwner,
    val node: InspectedNode,
    val role: InspectedRole,
    val state: InspectedState,
    val quarantineCode: String?,
    val bytes: Long?,
    val idSuffix: String,
)

/**
 * [decision] is the analysis outcome as a stable code; the counts are those of a ready listing.
 * [appliedForeign] counts the dataset's files from another installation that this database applied,
 * [absorbedFiles] the other datasets' files it applied that are still listed (the former-dataset
 * cleanup still pending), and [poisonFiles] those "Delete poison files" would remove: only the
 * files the debug uploads planted. [datasetIds] are the datasets any listed file names, sorted, so
 * a debug erase marker can be aimed at one; the screen shows them by suffix only.
 */
internal data class DriveInspection(
    val files: List<InspectedFile>,
    val decision: String,
    val toApply: Int,
    val uncoveredChanges: Int,
    val appliedForeign: Int = 0,
    val absorbedFiles: Int = 0,
    val poisonFiles: Int = 0,
    val datasetIds: List<DatasetId> = emptyList(),
)

/** What a read of Drive came to: an inspection, or the status code of the call that failed. */
internal sealed interface DriveReading {
  data class Inspected(val inspection: DriveInspection) : DriveReading

  data class Failed(val outcome: String) : DriveReading

  data object NoSyncState : DriveReading
}

/** The live rows of the tables the readout compares between two devices. */
internal data class RowCounts(
    val movimiento: Int,
    val cuenta: Int,
    val categoria: Int,
    val etiqueta: Int,
)

/**
 * The dataset's sync bookkeeping as the tools show it: counts, a phase, and a four-char suffix.
 * [hashPrefix] is the start of the canonical content hash and [rows] the live row counts, `null`
 * when they could not be read; two converged devices show the same of both.
 */
internal data class LocalSyncSnapshot(
    val hashPrefix: String?,
    val rows: RowCounts?,
    val outbox: Int,
    val verifiedBaseSuffix: String?,
    val stagedKind: SyncFileKind?,
    val pause: SyncPause?,
    val compactionPhase: CompactionPhase,
    val lastPublishAt: Instant?,
    val appliedFiles: Int,
    val quarantinedByReason: Map<String, Int>,
    val cleanupPending: Int,
)

/** The installation a listing is read from; [node] is `null` when it could not be read. */
internal data class InspectedInstallation(val dataset: DatasetId, val node: String?)

internal fun inspectListing(
    listing: Listing,
    installation: InspectedInstallation,
    decision: ListingDecision,
    applied: Set<String>,
    quarantined: Map<String, QuarantineReason>,
): DriveInspection {
  val ready = decision as? ListingDecision.Ready
  val current = ready?.currentBases.orEmpty().toSet()
  val protection = ready?.protectionBases.orEmpty().toSet()
  val absorbed = ready?.absorbed.orEmpty().map { it.fileId }.toSet()
  val files =
      listing.files
          .map { file ->
            val reason = quarantined[file.fileId]
            InspectedFile(
                kind = file.inspectedKind(),
                owner = file.inspectedOwner(installation.dataset),
                node = file.inspectedNode(installation.node),
                role =
                    when (file.fileId) {
                      in current -> InspectedRole.Current
                      in protection -> InspectedRole.Protection
                      in absorbed -> InspectedRole.Absorbed
                      else -> InspectedRole.Plain
                    },
                state =
                    when {
                      reason == QuarantineReason.Declined -> InspectedState.Declined
                      reason != null -> InspectedState.Quarantined
                      file.fileId in applied -> InspectedState.Applied
                      else -> InspectedState.Pending
                    },
                quarantineCode = reason?.takeIf { it != QuarantineReason.Declined }?.code,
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
      appliedForeign =
          files.count {
            it.owner == InspectedOwner.Own &&
                it.node == InspectedNode.Foreign &&
                it.state == InspectedState.Applied
          },
      absorbedFiles = files.count { it.role == InspectedRole.Absorbed },
      poisonFiles = listing.poisonFiles().size,
      datasetIds = listing.files.mapNotNull { it.namedDataset() }.distinct().sorted(),
  )
}

private fun SyncFile.namedDataset(): DatasetId? =
    when (this) {
      is SyncFile.Recognized -> datasetId
      is SyncFile.Unreadable -> datasetId
      is SyncFile.Unrecognized -> datasetId
      is SyncFile.EraseMarker -> null
      is SyncFile.UnreadableMarker -> null
    }

private fun SyncFile.inspectedKind(): InspectedKind =
    when (this) {
      is SyncFile.Recognized ->
          if (kind == SyncFileKind.Base) InspectedKind.Base else InspectedKind.Change
      is SyncFile.Unrecognized -> InspectedKind.Unrecognized
      is SyncFile.EraseMarker -> InspectedKind.EraseMarker
      is SyncFile.UnreadableMarker -> InspectedKind.UnreadableMarker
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

private fun SyncFile.inspectedNode(node: String?): InspectedNode =
    when {
      this !is SyncFile.Recognized || node == null -> InspectedNode.Unknown
      this.node == node -> InspectedNode.Own
      else -> InspectedNode.Foreign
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
