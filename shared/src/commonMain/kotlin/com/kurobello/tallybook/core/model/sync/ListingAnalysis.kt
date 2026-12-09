package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId

private const val COMPACTION_CHANGE_COUNT = 50
private const val COMPACTION_MIN_BYTES = 256L * 1024
private const val MAX_CURRENT_BASES = 8

/**
 * One listing of `appDataFolder` and the bookkeeping of this database. [knownManifests] maps a base
 * ID to the file IDs it includes, for the bases this database applied. [stagedFileId] is the file
 * this device created and has not acknowledged yet.
 */
data class ListingInput(
    val files: List<SyncFile>,
    val datasetId: DatasetId,
    val applied: Set<String>,
    val quarantined: Set<String>,
    val knownManifests: Map<String, Set<String>>,
    val lastKnownBases: Set<String>,
    val stagedFileId: String?,
    val maxFormatVersion: Int,
)

enum class ChoiceReason {
  OtherDataset,
  UnreadableBase,
  NotYetMergeable,
}

/** What this device may do after reading one listing. */
sealed interface ListingDecision {
  /** [fileIds] are the files this app cannot read; no publish, compaction or delete follows. */
  data class UpdateRequired(val fileIds: List<String>) : ListingDecision

  data class ChoiceRequired(val reason: ChoiceReason) : ListingDecision

  /**
   * No base is listed although this database applied some: the caller asks Drive for each of
   * [baseIds] by ID, and only two consecutive cycles of 404s mean the backups are gone.
   */
  data class ConfirmBasesMissing(val baseIds: Set<String>) : ListingDecision

  /** The dataset has no base: [manifest] names only listed files this database applied. */
  data class NeedsFirstBase(val manifest: List<String>) : ListingDecision

  /**
   * [toApply] lists unapplied files, current bases first; [unreadableChanges] are skipped and kept;
   * [datasetFiles] is every listed file of the dataset, the manifest of a compaction.
   */
  data class Ready(
      val toApply: List<SyncFile.Recognized>,
      val currentBases: List<String>,
      val protectionBases: List<String>,
      val uncoveredChanges: List<SyncFile.Recognized>,
      val unreadableChanges: List<String>,
      val datasetFiles: List<String>,
  ) : ListingDecision
}

/** What a compaction uploads and deletes; see the compaction section of the backup README. */
data class CompactionPlan(
    val manifest: List<String>,
    val download: List<String>,
    val supersedes: List<String>,
    val cleanup: List<String>,
)

/** Rules in precedence order; the first that applies decides. Pure: no I/O, no clock. */
fun analyze(input: ListingInput): ListingDecision =
    input.updateRequired()
        ?: input.choiceRequired()
        ?: input.confirmBasesMissing()
        ?: input.notYetMergeable()
        ?: input.needsFirstBase()
        ?: input.ready()

/**
 * When a compaction is due. Production always uses [Default]; a debug build may lower it to
 * exercise a compaction with a handful of files.
 */
data class CompactionThresholds(
    val changeCount: Int = COMPACTION_CHANGE_COUNT,
    val minBytes: Long = COMPACTION_MIN_BYTES,
) {
  init {
    require(changeCount >= 1) { "A compaction needs at least one change" }
    require(minBytes >= 0) { "The byte threshold cannot be negative" }
  }

  companion object {
    val Default = CompactionThresholds()
  }
}

/**
 * Uncovered changes reach [CompactionThresholds.changeCount] (50), or their bytes reach half the
 * base (at least 256 KiB). A change of unknown size counts as zero bytes: the count rule still
 * bounds it.
 */
fun compactionDue(
    ready: ListingDecision.Ready,
    baseBytes: Long,
    thresholds: CompactionThresholds = CompactionThresholds.Default,
): Boolean {
  val uncovered = ready.uncoveredChanges
  val bytes = uncovered.sumOf { it.size ?: 0L }
  return uncovered.size >= thresholds.changeCount ||
      bytes >= maxOf(thresholds.minBytes, baseBytes / 2)
}

/**
 * `null` unless the device is caught up, its outbox is empty, this is not the ON_STOP flush and the
 * listing has one to [MAX_CURRENT_BASES] current bases. The pause and fresh-listing preconditions
 * belong to the caller; the plan never downloads a protection base because a current one already
 * contains it.
 */
fun planCompaction(
    ready: ListingDecision.Ready,
    outboxEmpty: Boolean,
    onStop: Boolean,
): CompactionPlan? {
  val caughtUp = ready.toApply.isEmpty() && ready.unreadableChanges.isEmpty()
  val basesFit = ready.currentBases.size in 1..MAX_CURRENT_BASES
  val allowed = outboxEmpty && !onStop
  if (!allowed || !caughtUp || !basesFit) return null

  val current = ready.currentBases.toSet()
  return CompactionPlan(
      manifest = ready.datasetFiles,
      download = ready.currentBases + ready.uncoveredChanges.map { it.fileId },
      supersedes = ready.currentBases,
      cleanup = ready.datasetFiles.filter { it !in current },
  )
}
