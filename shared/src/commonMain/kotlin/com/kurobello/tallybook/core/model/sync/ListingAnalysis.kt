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
    val quarantined: Map<String, QuarantineReason>,
    val knownManifests: Map<String, Set<String>>,
    val lastKnownBases: Set<String>,
    val stagedFileId: String?,
    val maxFormatVersion: Int,
    val heldWinner: DatasetId? = null,
)

enum class ChoiceReason {
  UnreadableBase,
  OtherOwner,
}

/** What this device may do after reading one listing. */
sealed interface ListingDecision {
  /** [fileIds] are the files this app cannot read; no publish, compaction or delete follows. */
  data class UpdateRequired(val fileIds: List<String>) : ListingDecision

  /**
   * A file of a lower dataset this database has not applied is listed: this dataset must converge
   * into [winner]. Files of a higher dataset are ignored, that device converges into this one.
   */
  data class ConvergeTo(val winner: DatasetId) : ListingDecision

  data class ChoiceRequired(val reason: ChoiceReason) : ListingDecision

  /**
   * No base is listed although this database applied some: the caller asks Drive for each of
   * [baseIds] by ID, and only two consecutive cycles of 404s mean the backups are gone.
   */
  data class ConfirmBasesMissing(val baseIds: Set<String>) : ListingDecision

  /**
   * The dataset has no base: [manifest] names only listed dataset files this database applied,
   * never a file of [toApply] (see [Ready.toApply]), which the caller applies before publishing
   * anything.
   */
  data class NeedsFirstBase(val manifest: List<String>, val toApply: List<SyncFile.Recognized>) :
      ListingDecision

  /**
   * [toApply] lists the unapplied, unquarantined dataset files except protection bases (a current
   * base contains them, which its recorded manifest must say once it is applied), current bases
   * first and then changes, each group by file ID. [absorbed] are listed files of other datasets
   * whose rows this database holds. [unreadableChanges] are skipped and kept, and name pending
   * future-stamped files too, and never a file this database applied (itself or through an applied
   * base's manifest); [datasetFiles] is every listed, unquarantined dataset file, the manifest of a
   * compaction before the [absorbed] ones.
   */
  data class Ready(
      val toApply: List<SyncFile.Recognized>,
      val absorbed: List<SyncFile.Recognized>,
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
fun analyze(listed: ListingInput): ListingDecision {
  val input = listed.withoutDeclined()
  return input.updateRequired()
      ?: input.convergeTo()
      ?: input.choiceRequired()
      ?: input.confirmBasesMissing()
      ?: input.needsFirstBase()
      ?: input.ready()
}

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
 * bounds it. Absorbed files of a former dataset and more than [MAX_CURRENT_BASES] current bases
 * make it due whatever the changes: the leftovers of a round that superseded only eight would
 * otherwise sit below the thresholds for good.
 */
fun compactionDue(
    ready: ListingDecision.Ready,
    baseBytes: Long,
    thresholds: CompactionThresholds = CompactionThresholds.Default,
): Boolean {
  val uncovered = ready.uncoveredChanges
  val bytes = uncovered.sumOf { it.size ?: 0L }
  return ready.absorbed.isNotEmpty() ||
      ready.currentBases.size > MAX_CURRENT_BASES ||
      uncovered.size >= thresholds.changeCount ||
      bytes >= maxOf(thresholds.minBytes, baseBytes / 2)
}

/**
 * `null` unless the device is caught up (nothing to apply, no unreadable or pending change), its
 * outbox is empty, this is not the ON_STOP flush and the listing has a current base. The pause and
 * fresh-listing preconditions belong to the caller; the plan never downloads a protection base
 * because a current one already contains it.
 *
 * A base file lists at most [MAX_CURRENT_BASES] superseded bases, so with more current bases the
 * plan supersedes the first eight by file ID, still downloads and folds all of them (the local rows
 * contain them) and deletes none; a later round supersedes the rest.
 */
fun planCompaction(
    ready: ListingDecision.Ready,
    outboxEmpty: Boolean,
    onStop: Boolean,
): CompactionPlan? {
  val caughtUp = ready.toApply.isEmpty() && ready.unreadableChanges.isEmpty()
  val allowed = outboxEmpty && !onStop
  if (!allowed || !caughtUp || ready.currentBases.isEmpty()) return null

  val bases = ready.currentBases.sorted()
  val absorbed = ready.absorbed.map { it.fileId }
  val manifest = ready.datasetFiles + absorbed
  val current = bases.toSet()
  return CompactionPlan(
      manifest = manifest,
      download = bases + ready.uncoveredChanges.map { it.fileId } + absorbed,
      supersedes = bases.take(MAX_CURRENT_BASES),
      cleanup = manifest.filter { it !in current },
  )
}
