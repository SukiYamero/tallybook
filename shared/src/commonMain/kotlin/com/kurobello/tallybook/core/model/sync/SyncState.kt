package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** Whether the dataset's data has been fully moved in; only `Ready` datasets may publish. */
enum class AssociationState(val code: String) {
  Building("building"),
  Ready("ready"),
}

enum class CompactionPhase(val code: String) {
  None("none"),
  Uploading("uploading"),
  Cleaning("cleaning"),
}

/** What the association moved, kept so the UI can show it after a restart. */
@Serializable
data class AssociationCounts(val movimientos: Int, val cuentas: Int, val categorias: Int)

/** The file this device created or is about to create on Drive, with the digests it staged. */
data class StagedFile(val fileId: String, val kind: SyncFileKind, val digests: Digests)

/** [streak] counts consecutive failures with the same [reason]. */
data class SyncFailure(val reason: String, val streak: Int)

/**
 * Consecutive convergence attempts into [winner] that failed for a reason that does not pass by
 * itself. At [HOLD_STREAK] the dataset stops waiting for the convergence and goes on publishing to
 * its own files; a successful convergence replaces the database and with it this marker.
 */
data class ConvergenceBlock(val winner: DatasetId, val streak: Int) {
  val isHeld: Boolean
    get() = streak >= HOLD_STREAK

  companion object {
    const val HOLD_STREAK = 3
  }
}

/** The single `sync_state` row of a dataset; an absent row means the dataset has no association. */
data class SyncState(
    val ownerSubject: String,
    val association: AssociationState,
    val associationCounts: AssociationCounts?,
    val verifiedBaseFileId: String?,
    val lastKnownBases: List<String>,
    val missingStreak: Int,
    val staged: StagedFile?,
    val pause: SyncPause?,
    val pauseDetail: String?,
    val lastPublishAt: Instant?,
    val compactionPhase: CompactionPhase,
    val baseSizeAlert: Int,
    val failure: SyncFailure?,
    val convergenceBlock: ConvergenceBlock? = null,
) {
  /**
   * Whether the dataset has a base Drive holds: the one this device uploaded and verified, or one
   * it has seen listed (a joined device has one before it uploads anything). [verifiedBaseFileId]
   * stays the cleanup authority.
   */
  val hasBase: Boolean
    get() = verifiedBaseFileId != null || lastKnownBases.isNotEmpty()

  // The subject identifies a person and must not reach logs through the data-class default.
  override fun toString(): String = "SyncState(association=$association, pause=$pause)"
}
